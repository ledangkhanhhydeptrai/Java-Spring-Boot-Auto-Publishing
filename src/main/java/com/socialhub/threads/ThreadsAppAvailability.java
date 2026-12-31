package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.socialaccount.entity.SocialAccount;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * Read-only, opt-in issuer isolation. An authenticated debugger sample is a
 * reachability/authorization observation, not evidence that every grant works
 * or that a restriction was lifted. No identity transfers or job mutations.
 */
@Component
public final class ThreadsAppAvailability implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ThreadsAppAvailability.class);
    static final String HOLD = "THREADS_APP_CHECK_REQUIRED";
    enum State { DISABLED, UNKNOWN, HEALTHY, TECHNICAL_UNAVAILABLE, RATE_LIMITED, CHECK_REQUIRED, NO_VERIFIED_GRANT, STALE, QUARANTINED }
    record Observation(State state, Instant checkedAt) {}
    /** SQL fragment only uses fixed syntax; all issuer IDs are bound parameters. */
    record ClaimGate(String sql, Object[] args, Map<UUID,Grant> admissions,
                     boolean requireProof, ThreadsAppRegistry apps) {
        boolean matches(SocialAccount account) {
            if (account == null || !apps.mayUse(account.threadsOauthAppId) || account.threadsOauthGrantStartedAt == null || !requireProof) return false;
            var grant=admissions.get(account.id);
            return grant!=null && "THREADS".equals(account.platform) && "CONNECTED".equals(account.status)
                    && grant.matches(new Sample(account.id,account.threadsOauthAppId,account.externalAccountId,
                        account.accessTokenEncrypted,account.tokenExpiresAt,account.threadsOauthGrantStartedAt));
        }
    }
    private final ThreadsAppRegistry apps;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ThreadsEgressRoutes routes;
    private final Clock clock;
    private final Map<String, Observation> observations = new ConcurrentHashMap<>();
    private final Map<UUID, Grant> grants = new ConcurrentHashMap<>();
    private final Map<String, Instant> rateHolds = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService executor;
    private final Map<String, Instant> cycles = new ConcurrentHashMap<>();
    private final Set<String> maintenancePaused = ConcurrentHashMap.newKeySet();
    private static final long POLL_MS = 15000;
    private static final int BATCH_PER_APP = 2;
    private static final long RATE_HOLD_SECONDS = 900;
    record Sample(UUID id, String issuer, String subject, String encrypted, OffsetDateTime expiresAt,
                  OffsetDateTime grantStartedAt) {}
    // Never keep raw access tokens or ciphertext in the observation cache.
    record Grant(UUID id, String issuer, String appId, String subject, String digest,
                 OffsetDateTime expiresAt, OffsetDateTime grantStartedAt, Observation observation,
                 ThreadsReplyGrant.Verification verification) {
        boolean matches(Sample s) {
            return Objects.equals(id,s.id()) && Objects.equals(issuer,s.issuer())
                    && Objects.equals(subject,s.subject()) && Objects.equals(digest,digest(s.encrypted()))
                    && sameInstant(expiresAt,s.expiresAt()) && sameInstant(grantStartedAt,s.grantStartedAt());
        }
        private static String digest(String value) { return ThreadsAppAvailability.digest(value); }
    }

    private static boolean sameInstant(OffsetDateTime a, OffsetDateTime b) {
        return a==null ? b==null : b!=null && a.toInstant().equals(b.toInstant());
    }
    private static String digest(String encrypted) {
        if(encrypted==null) return null;
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(encrypted.getBytes(StandardCharsets.UTF_8))); }
        catch(java.security.NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable",e); }
    }

    @Value("${app.threads.app-health.enabled:false}") private boolean enabled;
    @Value("${app.threads.app-health.interval-ms:300000}") private long intervalMs = 300000;
    @Value("${app.threads.token-key:}") private String tokenKey;

    @org.springframework.beans.factory.annotation.Autowired
    public ThreadsAppAvailability(ThreadsAppRegistry apps, JdbcTemplate db, ObjectMapper json, ThreadsEgressRoutes routes) {
        this(apps, db, json, routes, Clock.systemUTC());
    }
    // Package-private deterministic clock for tests; Spring uses explicit public constructor.
    ThreadsAppAvailability(ThreadsAppRegistry apps, JdbcTemplate db, ObjectMapper json, ThreadsEgressRoutes routes, Clock clock) {
        this.apps=apps; this.db=db; this.json=json; this.routes=routes; this.clock=clock;
    }

    // Both the probe and atomic claim recheck the privacy and health exclusions.
    static final String HEALTH_GUARD = """
          AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
              AND (h.state IN ('AUTH_INVALID','ACCESS_DENIED') OR h.provider_subcode='2207051'))
        """;
    private static String privacyGuard(String appExpression) {
        return """
          AND NOT EXISTS(SELECT 1 FROM threads_privacy_requests r
              WHERE r.app_id=%s AND r.external_user_id=a.external_account_id
              AND (r.event_kind='DATA_DELETION' OR (r.event_kind='DEAUTHORIZE'
                   AND (a.threads_oauth_grant_started_at IS NULL OR r.issued_at>=a.threads_oauth_grant_started_at))))
        """.formatted(appExpression);
    }
    static final String SAMPLE_SQL = """
        SELECT a.id,a.threads_oauth_app_id,a.external_account_id,a.access_token_encrypted,
               a.token_expires_at,a.threads_oauth_grant_started_at
        FROM social_accounts a
        WHERE a.platform='THREADS' AND (a.threads_oauth_app_id=? OR (a.threads_oauth_app_id IS NULL AND ?))
          AND a.status='CONNECTED' AND a.token_expires_at>now()
          AND a.external_account_id ~ '^[0-9]+$'
          AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
        """ + HEALTH_GUARD + privacyGuard("?") + " ORDER BY a.id";

    private long interval() { return Math.max(60000, Math.min(intervalMs, 900000)); }
    // Only transient failures recheck sooner. No changes to grant admission, rate holds or sticky policy failures.
    static long recheckDelay(State state,long interval) {
        return state==State.TECHNICAL_UNAVAILABLE ? Math.min(interval,120000) : interval;
    }
    @Override public boolean isAutoStartup() { return true; }
    @Override public synchronized void start() {
        if (!enabled || isRunning()) return;
        var active = apps.configured().stream().filter(a -> apps.mayUse(a.id())).toList();
        if (active.isEmpty()) return;
        executor=Executors.newScheduledThreadPool(active.size(), r -> {
            Thread t=new Thread(r,"threads-app-health"); t.setDaemon(true); return t;
        });
        // One bounded, non-overlapping periodic task per eligible app. A slow
        // provider response on one app cannot stall the other app's health loop.
        for (var app : active)
            executor.scheduleWithFixedDelay(() -> tick(app), 1000, POLL_MS, TimeUnit.MILLISECONDS);
        log.info("[THREADS APP HEALTH] worker started pollMs={} grantIntervalMs={} apps={} quarantined={}",
                POLL_MS,interval(),active.size(),apps.quarantinedIds().size());
    }
    @Override public synchronized void stop() {
        if (executor != null) { executor.shutdownNow(); executor=null; }
        observations.clear(); grants.clear(); rateHolds.clear(); cycles.clear(); maintenancePaused.clear();
    }
    @Override public boolean isRunning() {
        var e=executor; return e!=null && !e.isShutdown();
    }
    Instant lastCycleAt() { return cycles.values().stream().max(Instant::compareTo).orElse(null); }
    Instant lastCycleAt(String issuer) {
        return apps.forIssuer(issuer).map(a -> cycles.get(a.id())).orElse(null);
    }

    void tick(ThreadsAppRegistry.App app) {
        if (!apps.mayUse(app.id()) || Thread.currentThread().isInterrupted()) return;
        try (var lease=MaintenanceGate.tryEnter()) {
            if (lease==null) {
                if(maintenancePaused.add(app.id())) log.info("[THREADS APP HEALTH] paused appId={}",app.id());
                return;
            }
            if(maintenancePaused.remove(app.id())) log.info("[THREADS APP HEALTH] resumed appId={}",app.id());
            if (!rateHeld(app.id())) probe(app);
            if (!Thread.currentThread().isInterrupted()) cycles.put(app.id(),clock.instant());
        } catch (RuntimeException e) {
            // Fail closed locally; preserve evidence and admissions for other apps.
            clearAppGrants(app.id());
            observe(app.id(), State.CHECK_REQUIRED);
            log.warn("[THREADS APP HEALTH] cycle failed appId={} type={}",app.id(),e.getClass().getSimpleName());
        }
    }
    private boolean rateHeld(String appId) {
        Instant until=rateHolds.get(appId);
        return until!=null && until.isAfter(clock.instant());
    }
    private void clearAppGrants(String appId) {
        grants.entrySet().removeIf(e->e.getValue().appId().equals(appId)
                && e.getValue().observation().state()!=State.CHECK_REQUIRED);
    }
    void probe(ThreadsAppRegistry.App app) {
        if(!apps.mayUse(app.id()) || rateHeld(app.id())) return;
        var samples=db.query(SAMPLE_SQL,(rs,n)->new Sample(rs.getObject(1,UUID.class),rs.getString(2),
                rs.getString(3),rs.getString(4),rs.getObject(5,OffsetDateTime.class),
                rs.getObject(6,OffsetDateTime.class)),app.id(),app.id().equals(apps.legacyId()),app.id());
        if(Thread.currentThread().isInterrupted()) return;
        var current=new HashMap<UUID,Sample>();
        for(var sample:samples) current.put(sample.id(),sample);
        grants.entrySet().removeIf(e->{
            var g=e.getValue();
            var sample=current.get(e.getKey());
            return g.appId().equals(app.id()) && (sample==null || !g.matches(sample));
        });
        // Oldest observation first; never starve older grants behind a healthy sample.
        var due=samples.stream().filter(s->{
            var g=grants.get(s.id());
            return g==null || !g.matches(s) || (g.observation().state()!=State.CHECK_REQUIRED
                    && !g.observation().checkedAt().plusMillis(recheckDelay(g.observation().state(),interval())).isAfter(clock.instant()));
        }).sorted(Comparator.<Sample,Instant>comparing(s->{
            var g=grants.get(s.id());
            return g==null || !g.matches(s) ? Instant.MIN : g.observation().checkedAt();
        }).thenComparing(Sample::id)).limit(BATCH_PER_APP).toList();
        for(var sample:due) {
            if(Thread.currentThread().isInterrupted()) return;
            ThreadsReplyGrant.Verification result;
            try {
                result=ThreadsReplyGrant.verify(routes.forAccount(sample.id()),json,app.id(),app.secret(),
                        sample.subject(),decrypt(sample.encrypted()),false,false);
            } catch(Exception e) {
                if(e instanceof InterruptedException) Thread.currentThread().interrupt();
                result=new ThreadsReplyGrant.Verification(ThreadsReplyGrant.Outcome.UNEXPECTED_RESPONSE,-1,-1,-1);
            }
            if(Thread.currentThread().isInterrupted()) return;
            recordProbe(app.id(),sample,result);
            if(rateHeld(app.id())) return;
        }
        if(Thread.currentThread().isInterrupted()) return;
        State overall=State.NO_VERIFIED_GRANT;
        for(var sample:samples) {
            var g=grants.get(sample.id());
            if(g==null || !g.matches(sample)) continue;
            var state=fresh(g.observation()).state();
            if(state==State.HEALTHY) { overall=state; break; }
            if(overall==State.NO_VERIFIED_GRANT || state==State.CHECK_REQUIRED) overall=state;
        }
        if(!Thread.currentThread().isInterrupted()) observe(app.id(),overall);
    }

    // A successful authenticated probe applies only to the exact grant sampled.
    void recordProbe(String appId, Sample sample, ThreadsReplyGrant.Verification result) {
        if(!apps.mayUse(appId) || apps.forIssuer(sample.issuer()).filter(a->a.id().equals(appId)).isEmpty()) return;
        State state=classify(List.of(result));
        if(result.outcome()==ThreadsReplyGrant.Outcome.RATE_LIMITED) {
            rateHolds.put(appId,clock.instant().plusSeconds(RATE_HOLD_SECONDS));
            clearAppGrants(appId);
            observe(appId,State.RATE_LIMITED);
            return;
        }
        if(rateHeld(appId)) return;
        var old=grants.get(sample.id());
        // A successful debugger response alone does not prove that a policy/auth
        // rejection was lifted. Hold the same grant until its credentials change.
        if(old!=null && old.appId().equals(appId) && old.matches(sample)
                && old.observation().state()==State.CHECK_REQUIRED) return;
        var previous=grants.put(sample.id(),new Grant(sample.id(),sample.issuer(),appId,sample.subject(),
                digest(sample.encrypted()),sample.expiresAt(),sample.grantStartedAt(),new Observation(state,clock.instant()),result));
        if(previous==null || previous.observation().state()!=state
                || !Objects.equals(previous.verification().transportState(),result.transportState()))
            log.info("[THREADS APP HEALTH] appId={} accountId={} state={} http={} code={} subcode={} transport={}",
                    appId,sample.id(),state,result.http(),result.code(),result.subcode(),result.transportState());
    }

    static State classify(List<ThreadsReplyGrant.Verification> results) {
        if(results.isEmpty()) return State.NO_VERIFIED_GRANT;
        // Explicit policy/auth signals override a transient HTTP label.
        if(results.stream().anyMatch(r->r.code()==190 || r.code()==10 || r.code()==200 || r.subcode()==2207051))
            return State.CHECK_REQUIRED;
        if(results.stream().anyMatch(r->r.outcome()==ThreadsReplyGrant.Outcome.RATE_LIMITED))
            return State.RATE_LIMITED;
        if(results.stream().anyMatch(ThreadsReplyGrant.Verification::verified)) return State.HEALTHY;
        if(results.stream().allMatch(r->r.outcome()==ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE
                && r.code()<=0 && r.subcode()<=0
                && (r.http()==-1 || r.http()==408 || r.http()>=500 && r.http()<=599
                || r.http()==407 && "PROXY_AUTH_REQUIRED".equals(r.transportState()))))
            return State.TECHNICAL_UNAVAILABLE;
        return State.CHECK_REQUIRED;
    }

    void observe(String appId, State state) {
        if(!apps.mayUse(appId)) return;
        var previous=observations.put(appId,new Observation(state,clock.instant()));
        if(previous==null || previous.state()!=state)
            log.info("[THREADS APP HEALTH] appId={} state={} previous={}",appId,state,previous==null?"UNKNOWN":previous.state());
    }

    private Observation fresh(Observation o) {
        if(o.state()!=State.CHECK_REQUIRED && !o.checkedAt().plusMillis(interval()*3).isAfter(clock.instant()))
            return new Observation(State.STALE,o.checkedAt());
        return o;
    }
    Observation status(String issuer) {
        if(apps.isQuarantined(issuer)) return new Observation(State.QUARANTINED,null);
        if(!enabled) return new Observation(State.DISABLED,null);
        var app=apps.forIssuer(issuer).orElse(null);
        if(app==null) return new Observation(State.CHECK_REQUIRED,null);
        var o=observations.get(app.id());
        if(o==null) return new Observation(State.UNKNOWN,null);
        if(rateHeld(app.id())) return new Observation(State.RATE_LIMITED,o.checkedAt());
        return fresh(o);
    }
    Observation grantStatus(SocialAccount account) {
        if(account==null) return new Observation(State.CHECK_REQUIRED,null);
        if(apps.isQuarantined(account.threadsOauthAppId)) return new Observation(State.QUARANTINED,null);
        if(!enabled) return new Observation(State.DISABLED,null);
        var app=apps.forAccount(account).orElse(null);
        if(app==null || account.id==null || !"THREADS".equals(account.platform)
                || !"CONNECTED".equals(account.status) || account.tokenExpiresAt==null
                || !account.tokenExpiresAt.toInstant().isAfter(clock.instant()))
            return new Observation(State.CHECK_REQUIRED,null);
        if(rateHeld(app.id())) return status(account.threadsOauthAppId);
        var g=grants.get(account.id);
        if(g==null || !g.appId().equals(app.id()) || !g.matches(new Sample(account.id,account.threadsOauthAppId,
                account.externalAccountId,account.accessTokenEncrypted,account.tokenExpiresAt,account.threadsOauthGrantStartedAt)))
            return new Observation(State.UNKNOWN,null);
        return fresh(g.observation());
    }
    /** Read-only, sanitized evidence for the current exact credential only. */
    ThreadsReplyGrant.Verification grantDiagnostic(SocialAccount account) {
        if (!enabled || account == null || account.id == null || apps.isQuarantined(account.threadsOauthAppId)) return null;
        var app = apps.forAccount(account).orElse(null);
        var g = grants.get(account.id);
        if (app == null || g == null || !g.appId().equals(app.id())
                || !g.matches(new Sample(account.id, account.threadsOauthAppId, account.externalAccountId,
                    account.accessTokenEncrypted, account.tokenExpiresAt, account.threadsOauthGrantStartedAt))) return null;
        return g.verification();
    }

    boolean allows(SocialAccount account) {
        var state=grantStatus(account).state();
        return account!=null && apps.mayUse(account.threadsOauthAppId) && account.threadsOauthGrantStartedAt!=null
                && state==State.HEALTHY && status(account.threadsOauthAppId).state()==State.HEALTHY;
    }

    /**
     * Only for a brand-new OAuth admission, never for reconnect or publishing.
     * Require current, complete, issuer-proven samples from the source app.
     * An excluded, unknown, legacy, expired, rate-limited or policy-held source
     * row prevents automatic selection. No credential is sent by this method.
     */
    boolean canFallbackNewOAuth(String source, String target) {
        if (!enabled || source == null || target == null || source.equals(target)
                || !apps.mayUse(source) || !apps.mayUse(target)
                || status(source).state()!=State.TECHNICAL_UNAVAILABLE
                || status(target).state()!=State.HEALTHY || rateHeld(source) || rateHeld(target))
            return false;
        var from = currentSamples(source);
        var to = currentSamples(target);
        // Do not infer an app outage from one token or from filtered-out policy holds.
        Long total = db.queryForObject("""
            SELECT count(*) FROM social_accounts
            WHERE platform='THREADS' AND (threads_oauth_app_id=? OR (threads_oauth_app_id IS NULL AND ?))
            """,Long.class,source,source.equals(apps.legacyId()));
        return total!=null && total==from.size() && from.size()>=2
                && from.stream().map(Sample::subject).distinct().count()>=2
                && from.stream().allMatch(s->exactState(s,source,State.TECHNICAL_UNAVAILABLE))
                && to.stream().anyMatch(s->exactState(s,target,State.HEALTHY));
    }

    private List<Sample> currentSamples(String appId) {
        return db.query(SAMPLE_SQL,(rs,n)->new Sample(rs.getObject(1,UUID.class),rs.getString(2),
                rs.getString(3),rs.getString(4),rs.getObject(5,OffsetDateTime.class),
                rs.getObject(6,OffsetDateTime.class)),appId,appId.equals(apps.legacyId()),appId);
    }

    private boolean exactState(Sample sample,String appId,State expected) {
        if (!appId.equals(sample.issuer()) || sample.grantStartedAt()==null
                || sample.expiresAt()==null || !sample.expiresAt().toInstant().isAfter(clock.instant()))
            return false;
        var g=grants.get(sample.id());
        return g!=null && appId.equals(g.appId()) && g.matches(sample)
                && fresh(g.observation()).state()==expected;
    }

    ClaimGate claimGate() {
        if(!enabled) return new ClaimGate(" AND FALSE ",new Object[0],Map.of(),true,apps);
        var eligible=grants.values().stream()
                .filter(g->g.issuer()!=null && g.issuer().equals(g.appId()) && apps.mayUse(g.issuer())
                        && g.grantStartedAt()!=null && !rateHeld(g.appId()) && status(g.issuer()).state()==State.HEALTHY
                        && fresh(g.observation()).state()==State.HEALTHY
                        && g.expiresAt()!=null && g.expiresAt().toInstant().isAfter(clock.instant()))
                .sorted(Comparator.comparing(Grant::id)).toList();
        if(eligible.isEmpty()) return new ClaimGate(" AND FALSE ",new Object[0],Map.of(),true,apps);
        var args=new ArrayList<Object>();
        var admissions=new HashMap<UUID,Grant>();
        for(var g:eligible) {
            admissions.put(g.id(),g);
            Collections.addAll(args,g.id(),g.issuer(),g.subject(),g.digest(),g.appId(),g.expiresAt(),g.grantStartedAt(),
                    OffsetDateTime.ofInstant(g.observation().checkedAt().plusMillis(interval()*3),ZoneOffset.UTC));
        }
        // Bound values; the claim checks the exact ciphertext digest, issuer and grant timestamps
        // under the existing account lock. A later reconnect must obtain its own proof.
        String values=String.join(",",Collections.nCopies(eligible.size(),
                "(CAST(? AS uuid),CAST(? AS varchar),CAST(? AS varchar),CAST(? AS varchar),CAST(? AS varchar),CAST(? AS timestamptz),CAST(? AS timestamptz),CAST(? AS timestamptz))"));
        return new ClaimGate(" AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now() "
                +HEALTH_GUARD+" AND EXISTS(SELECT 1 FROM (VALUES "+values
                +") AS v(account_id,issuer,subject,token_digest,app_id,expires_at,grant_started_at,valid_until)"
                +"""
                 WHERE a.id=v.account_id AND a.threads_oauth_app_id IS NOT DISTINCT FROM v.issuer
                   AND a.external_account_id=v.subject
                   AND encode(sha256(convert_to(a.access_token_encrypted,'UTF8')),'hex')=v.token_digest
                   AND a.token_expires_at=v.expires_at
                   AND a.threads_oauth_grant_started_at IS NOT DISTINCT FROM v.grant_started_at
                   AND v.valid_until>now()
                 """+privacyGuard("v.app_id")+") ",args.toArray(),Map.copyOf(admissions),true,apps);
    }

    public record Eligibility(String appId, String appName, boolean provenIssuer,
                              boolean eligible, String reason, boolean canReconnect) {}

    public Eligibility eligibility(UUID workspace, SocialAccount account) {
        String issuer=account.threadsOauthAppId;
        String appId=issuer==null ? apps.legacyId() : issuer;
        if (appId!=null && appId.isBlank()) appId=null;
        boolean reconnect=apps.mayUse(appId);
        String reason;
        if (apps.isQuarantined(issuer)) reason="APP_QUARANTINED";
        else if (issuer==null || account.threadsOauthGrantStartedAt==null) reason="ISSUER_UNVERIFIED";
        else if (!reconnect) reason="APP_NOT_CONFIGURED";
        else if (grantStatus(account).state()!=State.HEALTHY) reason="GRANT_" + grantStatus(account).state().name();
        else if (status(issuer).state()!=State.HEALTHY) reason="APP_" + status(issuer).state().name();
        else if (!eligibleForAllocation(workspace,account.id)) reason="ACCOUNT_HELD";
        else reason="ELIGIBLE";
        return new Eligibility(appId,apps.appName(appId),issuer!=null && account.threadsOauthGrantStartedAt!=null,
                "ELIGIBLE".equals(reason),reason,reconnect);
    }

    public boolean eligibleForAllocation(UUID workspace, UUID accountId) {
        var gate=claimGate();
        if (!gate.admissions().containsKey(accountId)) return false;
        var args=new ArrayList<Object>();
        Collections.addAll(args,accountId,workspace);
        Collections.addAll(args,gate.args());
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM social_accounts a WHERE a.id=? AND a.workspace_id=?"
                +gate.sql()+")",Boolean.class,args.toArray()));
    }

    // Revalidate both the claimed credential and the current admission before remote writes.
    boolean stillAllowed(UUID accountId, ClaimGate original) {
        var current=claimGate();
        if (!original.admissions().containsKey(accountId) || !current.admissions().containsKey(accountId)) return false;
        var args=new ArrayList<Object>();
        args.add(accountId);
        Collections.addAll(args,original.args());
        Collections.addAll(args,current.args());
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM social_accounts a WHERE a.id=?"
                +original.sql()+current.sql()+")",Boolean.class,args.toArray()));
    }

    private String decrypt(String value) throws Exception {
        if(value==null || !value.startsWith("aesgcm:v1:")) throw new IllegalArgumentException("Missing token");
        byte[] key=Base64.getDecoder().decode(tokenKey);
        byte[] packed=Base64.getDecoder().decode(value.substring("aesgcm:v1:".length()));
        if(key.length!=32 || packed.length<29) throw new IllegalArgumentException("Invalid encrypted token");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,Arrays.copyOfRange(packed,0,12)));
        return new String(cipher.doFinal(Arrays.copyOfRange(packed,12,packed.length)),StandardCharsets.UTF_8);
    }
}
