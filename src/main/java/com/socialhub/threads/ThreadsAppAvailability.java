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
    enum State { DISABLED, UNKNOWN, HEALTHY, TECHNICAL_UNAVAILABLE, RATE_LIMITED, CHECK_REQUIRED, NO_VERIFIED_GRANT, STALE }
    record Observation(State state, Instant checkedAt) {}
    /** SQL fragment only uses fixed syntax; all issuer IDs are bound parameters. */
    record ClaimGate(String sql, Object[] args) {}
    private final ThreadsAppRegistry apps;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ThreadsEgressRoutes routes;
    private final Clock clock;
    private final Map<String, Observation> observations = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService executor;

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

    static final String SAMPLE_SQL = """
        SELECT a.id,a.external_account_id,a.access_token_encrypted
        FROM social_accounts a
        WHERE a.platform='THREADS' AND a.threads_oauth_app_id=?
          AND a.status='CONNECTED' AND a.token_expires_at>now()
          AND a.external_account_id ~ '^[0-9]+$'
          AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
          AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
              AND (h.state IN ('AUTH_INVALID','ACCESS_DENIED') OR h.provider_subcode='2207051'))
          AND NOT EXISTS(SELECT 1 FROM threads_privacy_requests r
              WHERE r.app_id=a.threads_oauth_app_id AND r.external_user_id=a.external_account_id
              AND (r.event_kind='DATA_DELETION' OR
                   (r.event_kind='DEAUTHORIZE' AND r.issued_at>=a.threads_oauth_grant_started_at)))
        ORDER BY a.last_connected_at DESC NULLS LAST,a.id LIMIT 2
        """;

    private static final class Sample {
        final UUID id; final String externalId, encrypted;
        Sample(UUID id, String externalId, String encrypted) {
            this.id=id; this.externalId=externalId; this.encrypted=encrypted;
        }
    }

    private long interval() { return Math.max(60000, Math.min(intervalMs, 900000)); }
    @Override public synchronized void start() {
        if (!enabled || isRunning()) return;
        executor=Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t=new Thread(r,"threads-app-health"); t.setDaemon(true); return t;
        });
        executor.scheduleWithFixedDelay(this::tick, 1000, interval(), TimeUnit.MILLISECONDS);
    }
    @Override public synchronized void stop() {
        if (executor != null) { executor.shutdownNow(); executor=null; }
        observations.clear();
    }
    @Override public boolean isRunning() {
        var e=executor; return e!=null && !e.isShutdown();
    }
    private void tick() {
        try (var lease=MaintenanceGate.tryEnter()) {
            if (lease==null) return;
            for (var app:apps.configured()) {
                if (Thread.currentThread().isInterrupted()) return;
                var last=observations.get(app.id());
                if(last!=null && last.state()==State.RATE_LIMITED
                        && last.checkedAt().plusSeconds(900).isAfter(clock.instant())) continue;
                try { observe(app.id(), probe(app)); }
                catch (RuntimeException e) {
                    observe(app.id(), State.CHECK_REQUIRED);
                    log.warn("[THREADS APP HEALTH] probe failed appId={} type={}",app.id(),e.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException e) {
            log.warn("[THREADS APP HEALTH] cycle failed type={}",e.getClass().getSimpleName());
        }
    }
    private State probe(ThreadsAppRegistry.App app) {
        var samples=db.query(SAMPLE_SQL,(rs,n)->new Sample(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3)),app.id());
        if (samples.isEmpty()) return State.NO_VERIFIED_GRANT;
        var results=new ArrayList<ThreadsReplyGrant.Verification>();
        for(var sample:samples) {
            if(Thread.currentThread().isInterrupted()) return State.CHECK_REQUIRED;
            try {
                var result=ThreadsReplyGrant.verify(routes.forAccount(sample.id),json,app.id(),app.secret(),
                        sample.externalId,decrypt(sample.encrypted),false,false);
                results.add(result);
                if(result.verified() || result.outcome()==ThreadsReplyGrant.Outcome.RATE_LIMITED) break;
            } catch(Exception e) {
                if(e instanceof InterruptedException) Thread.currentThread().interrupt();
                results.add(new ThreadsReplyGrant.Verification(ThreadsReplyGrant.Outcome.UNEXPECTED_RESPONSE,-1,-1,-1));
            }
        }
        return classify(results);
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
                && (r.http()==-1 || r.http()==408 || r.http()>=500 && r.http()<=599)))
            return State.TECHNICAL_UNAVAILABLE;
        return State.CHECK_REQUIRED;
    }

    void observe(String appId, State state) {
        if(apps.byId(appId).isEmpty()) return;
        var previous=observations.put(appId,new Observation(state,clock.instant()));
        if(previous==null || previous.state()!=state)
            log.info("[THREADS APP HEALTH] appId={} state={} previous={}",appId,state,previous==null?"UNKNOWN":previous.state());
    }

    Observation status(String issuer) {
        if(!enabled) return new Observation(State.DISABLED,null);
        var app=apps.forIssuer(issuer).orElse(null);
        if(app==null) return new Observation(State.CHECK_REQUIRED,null);
        var o=observations.get(app.id());
        if(o==null) return new Observation(State.UNKNOWN,null);
        if(!o.checkedAt().plusMillis(interval()*3).isAfter(clock.instant()))
            return new Observation(State.STALE,o.checkedAt());
        return o;
    }
    boolean allows(SocialAccount account) {
        var state=status(account.threadsOauthAppId).state();
        return state==State.DISABLED || state==State.HEALTHY;
    }

    ClaimGate claimGate() {
        if(!enabled) return new ClaimGate("",new Object[0]);
        List<String> ids=apps.configured().stream().map(ThreadsAppRegistry.App::id)
                .filter(id->status(id).state()==State.HEALTHY).toList();
        if(ids.isEmpty()) return new ClaimGate(" AND FALSE ",new Object[0]);
        var args=new ArrayList<Object>();
        args.add(apps.legacyId());
        args.addAll(ids);
        return new ClaimGate(" AND COALESCE(a.threads_oauth_app_id, CAST(? AS varchar)) IN ("+
                String.join(",",Collections.nCopies(ids.size(),"?"))+") ",args.toArray());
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
