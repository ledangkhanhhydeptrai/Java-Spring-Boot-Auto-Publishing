package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Read-only opt-in pilot. Uses existing DB mappings and authorized root media IDs.
 * No scheduler, Sheet request, migration, publishing write or automatic retry.
 */
@Service
public final class ThreadsAnalyticsService {
    static final int CANDIDATE_CAP = 2000;
    static final int BATCH = 3;
    private static final int CACHE_CAP = 5000;
    private static final long SUCCESS_TTL = 24 * 3600;
    private static final long FAILURE_TTL = 15 * 60;
    private static final String PUBLISHED_FROM = """
            FROM company_sheet_sources s
            JOIN company_sheet_dispatch_jobs m ON m.source_id=s.id
            JOIN publishing_jobs j ON j.id=m.job_id
            JOIN company_sheet_draft_rows d ON d.source_id=s.id
                 AND d.source_row_number=m.source_row_number AND d.post_id=j.post_id
            JOIN posts p ON p.id=j.post_id AND p.workspace_id=s.workspace_id
            JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id
            WHERE s.workspace_id=? AND s.id=? AND s.target_platform='THREADS'
              AND j.status='PUBLISHED' AND a.platform='THREADS'
            """;

    private final JdbcTemplate db;
    private final SocialAccountRepository accounts;
    private final ThreadsAppRegistry apps;
    private final ThreadsAppAvailability availability;
    private final ThreadsEgressRoutes routes;
    private final ThreadsAnalyticsClient client;
    private final Clock clock;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private final Map<Key, Entry> cache = new LinkedHashMap<>();
    private final Map<GrantKey, Hold> holds = new LinkedHashMap<>();
    private volatile Instant nextRefreshAt = Instant.EPOCH;

    @Value("${app.threads.analytics.enabled:false}") private boolean enabled;
    @Value("${app.threads.token-key:}") private String tokenKey;

    @org.springframework.beans.factory.annotation.Autowired
    public ThreadsAnalyticsService(JdbcTemplate db, SocialAccountRepository accounts, ThreadsAppRegistry apps,
            ThreadsAppAvailability availability, ThreadsEgressRoutes routes, ObjectMapper json) {
        this(db, accounts, apps, availability, routes, new ThreadsAnalyticsClient(json), Clock.systemUTC());
    }

    ThreadsAnalyticsService(JdbcTemplate db, SocialAccountRepository accounts, ThreadsAppRegistry apps,
            ThreadsAppAvailability availability, ThreadsEgressRoutes routes, ThreadsAnalyticsClient client, Clock clock) {
        this.db=db; this.accounts=accounts; this.apps=apps; this.availability=availability;
        this.routes=routes; this.client=client; this.clock=clock;
    }

    public record Source(UUID sourceId, String brandName, String tabName) {}
    public record Sources(boolean enabled, List<Source> sources) {}
    record Candidate(UUID jobId, int sheetRow, UUID accountId, String mediaId, String publishedUrl,
                     OffsetDateTime publishedAt, long total) {}
    private record GrantKey(UUID workspace, UUID account, String fingerprint) {}
    private record Key(GrantKey grant, UUID source, UUID job, String media) {}
    private record Entry(ThreadsAnalyticsClient.Result result, Instant checkedAt, Instant expiresAt) {}
    private record Hold(String reason, Instant until) {}
    private record Context(SocialAccount account, String reason, GrantKey grant, boolean eligible) {}
    public record Row(Integer rank, UUID jobId, int sheetRow, UUID accountId, String displayName,
                      String appId, String publishedUrl, OffsetDateTime publishedAt, String state,
                      Instant checkedAt, Long score, Long engagement, ThreadsAnalyticsMetrics.Metrics metrics) {}
    public record Ranking(boolean enabled, Source source, String metric, long totalPublishedJobs, int scannedJobs,
                          boolean candidateLimitReached, int rankedJobs, int withMetrics, int blockedJobs,
                          int notFetchedJobs, int failedOrMissingMetricJobs, Instant nextRefreshAt,
                          int offset, int limit, List<Row> rows) {}
    public record RefreshResult(int attempted, int successful, String state, Instant nextRefreshAt) {}

    Sources sources(UUID workspace) {
        return new Sources(enabled, db.query("""
                SELECT id,brand_name,tab_name FROM company_sheet_sources
                WHERE workspace_id=? AND archived_at IS NULL AND target_platform='THREADS' ORDER BY brand_name,tab_name,id
                """, (r,n) -> new Source(r.getObject(1, UUID.class),r.getString(2),r.getString(3)), workspace));
    }

    private Source source(UUID workspace, UUID sourceId) {
        var rows = db.query("""
                SELECT id,brand_name,tab_name FROM company_sheet_sources
                WHERE workspace_id=? AND id=? AND target_platform='THREADS'
                """, (r,n) -> new Source(r.getObject(1, UUID.class),r.getString(2),r.getString(3)), workspace, sourceId);
        if (rows.size()!=1) throw new ApiException(HttpStatus.NOT_FOUND,"Threads source not found");
        return rows.getFirst();
    }

    private List<Candidate> candidates(UUID workspace, UUID sourceId) {
        return db.query("""
                SELECT j.id,m.source_row_number,a.id,j.external_post_id,j.published_url,j.published_at,
                       COUNT(*) OVER () AS total
                """ + PUBLISHED_FROM + " ORDER BY m.source_row_number,j.id LIMIT ?",
                (r,n) -> new Candidate(r.getObject(1,UUID.class),r.getInt(2),r.getObject(3,UUID.class),
                        r.getString(4),r.getString(5),r.getObject(6,OffsetDateTime.class),r.getLong(7)),
                workspace,sourceId,CANDIDATE_CAP);
    }

    private Map<UUID, Context> contexts(UUID workspace) {
        Map<UUID, Context> result = new HashMap<>();
        for (SocialAccount a : accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")) {
            var e = availability.eligibility(workspace,a);
            GrantKey key = new GrantKey(workspace,a.id,ThreadsReconnectIdentity.fingerprint(a));
            boolean eligible = e.eligible() && e.provenIssuer() && apps.mayUse(a.threadsOauthAppId);
            String reason=eligible?"ELIGIBLE":apps.isQuarantined(a.threadsOauthAppId)?"APP_QUARANTINED"
                    : a.threadsOauthAppId==null || !e.provenIssuer()?"ISSUER_UNVERIFIED"
                    : !apps.mayUse(a.threadsOauthAppId)?"APP_NOT_CONFIGURED":e.reason();
            result.put(a.id,new Context(a,reason,key,eligible));
        }
        return result;
    }

    Ranking ranking(UUID workspace, UUID sourceId, ThreadsAnalyticsMetrics.Sort sort, int offset, int limit) {
        if (offset < 0 || offset > CANDIDATE_CAP || limit < 1 || limit > 200)
            throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid analytics pagination");
        Source source = source(workspace,sourceId);
        List<Candidate> candidates = candidates(workspace,sourceId);
        Map<UUID, Context> contexts = contexts(workspace);
        Instant now = clock.instant();
        List<Row> rows = new ArrayList<>();
        int metricsCount=0,blocked=0,pending=0,failed=0,ranked=0;
        for (Candidate c : candidates) {
            Context context=contexts.get(c.accountId());
            SocialAccount a=context==null?null:context.account();
            String state;
            Entry entry=null;
            if (context==null || !context.eligible()) {
                state=context==null?"ACCOUNT_UNAVAILABLE":context.reason(); blocked++;
            } else if (!ThreadsAnalyticsClient.numeric(c.mediaId())) {
                state="MEDIA_ID_UNAVAILABLE"; blocked++;
            } else if (!enabled) {
                state="ANALYTICS_DISABLED"; pending++;
            } else {
                Hold hold=hold(context.grant(),now);
                if (hold!=null) { state=hold.reason(); failed++; }
                else {
                    entry=entry(new Key(context.grant(),sourceId,c.jobId(),c.mediaId()),now);
                    if (entry==null) { state="NOT_FETCHED"; pending++; }
                    else {
                        var value=entry.result().metrics();
                        state=entry.result().state().name();
                        if (value!=null) metricsCount++;
                        if (value==null || value.value(sort)==null) {
                            if (value!=null) state="METRIC_UNAVAILABLE";
                            failed++;
                        } else ranked++;
                    }
                }
            }
            var m=entry==null?null:entry.result().metrics();
            rows.add(new Row(null,c.jobId(),c.sheetRow(),c.accountId(),a==null?null:a.displayName,
                    a==null?null:a.threadsOauthAppId,c.publishedUrl(),c.publishedAt(),state,
                    entry==null?null:entry.checkedAt(),m==null?null:m.value(sort),m==null?null:m.engagement(),m));
        }
        rows.sort(Comparator.comparing(Row::score,Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingInt(Row::sheetRow).thenComparing(Row::jobId));
        List<Row> page=new ArrayList<>();
        for(int i=offset;i<Math.min(rows.size(),offset+limit);i++) {
            Row r=rows.get(i);
            page.add(new Row(r.score()==null?null:i+1,r.jobId(),r.sheetRow(),r.accountId(),r.displayName(),r.appId(),
                    r.publishedUrl(),r.publishedAt(),r.state(),r.checkedAt(),r.score(),r.engagement(),r.metrics()));
        }
        long total=candidates.isEmpty()?0:candidates.getFirst().total();
        return new Ranking(enabled,source,sort.name(),total,candidates.size(),total>candidates.size(),
                ranked,metricsCount,blocked,pending,failed,nextRefreshAt,offset,limit,List.copyOf(page));
    }

    RefreshResult refresh(UUID workspace, UUID sourceId) {
        source(workspace,sourceId); // reject another workspace's source before acquiring global capacity
        if (!enabled) return new RefreshResult(0,0,"ANALYTICS_DISABLED",nextRefreshAt);
        if (!refreshLock.tryLock()) return new RefreshResult(0,0,"REFRESH_BUSY",nextRefreshAt);
        try {
            Instant now=clock.instant();
            if(now.isBefore(nextRefreshAt)) return new RefreshResult(0,0,"REFRESH_COOLDOWN",nextRefreshAt);
            nextRefreshAt=now.plusSeconds(60);
            List<Candidate> candidates=candidates(workspace,sourceId);
            Map<UUID, Context> contexts=contexts(workspace);
            int attempted=0,success=0;
            String state="NO_PENDING_ELIGIBLE_ROWS";
            for(Candidate c:candidates) {
                if(attempted>=BATCH || Thread.currentThread().isInterrupted()) break;
                Context context=contexts.get(c.accountId());
                if(context==null || !context.eligible() || !ThreadsAnalyticsClient.numeric(c.mediaId())) continue;
                Key key=new Key(context.grant(),sourceId,c.jobId(),c.mediaId());
                now=clock.instant();
                if(hold(context.grant(),now)!=null || entry(key,now)!=null) continue;
                attempted++;
                var outcome=fetch(workspace,sourceId,c,context);
                state=outcome.state().name();
                now=clock.instant();
                put(key,outcome,now);
                if(outcome.state()==ThreadsAnalyticsClient.State.OK) { success++; continue; }
                if(outcome.state()==ThreadsAnalyticsClient.State.RATE_LIMITED) {
                    nextRefreshAt=now.plusSeconds(Math.max(900,outcome.retryAfterSeconds())); break;
                }
                if(outcome.state()==ThreadsAnalyticsClient.State.TEMPORARY_UNAVAILABLE) {
                    nextRefreshAt=now.plusSeconds(Math.max(300,outcome.retryAfterSeconds())); break;
                }
                // Stop this batch on permission/policy rejection, not a fallback or rapid retry.
                if(outcome.state()!=ThreadsAnalyticsClient.State.METRICS_UNAVAILABLE) break;
            }
            if(attempted>0 && success==attempted) state="OK";
            return new RefreshResult(attempted,success,state,nextRefreshAt);
        } finally { refreshLock.unlock(); }
    }

    private ThreadsAnalyticsClient.Result fetch(UUID workspace, UUID sourceId, Candidate c, Context context) {
        try {
            SocialAccount a=current(workspace,c.accountId(),context);
            if(a==null || !currentCandidate(workspace,sourceId,c)) return result(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED);
            var app=apps.byId(a.threadsOauthAppId).orElse(null);
            String token=ThreadsAnalyticsClient.decrypt(a.accessTokenEncrypted,tokenKey);
            HttpClient http=routes.forAccount(a.id);
            var verified=client.verify(http,app,a.externalAccountId,token);
            if(verified.state()!=ThreadsAnalyticsClient.State.OK) {
                if(verified.state()!=ThreadsAnalyticsClient.State.TEMPORARY_UNAVAILABLE && verified.state()!=ThreadsAnalyticsClient.State.RATE_LIMITED)
                    blockGrant(context.grant(),verified.state().name(),clock.instant());
                return new ThreadsAnalyticsClient.Result(verified.state(),null,verified.retryAfterSeconds());
            }
            // Re-read the exact grant, admission and route after the remote verification.
            if(current(workspace,c.accountId(),context)==null || !currentCandidate(workspace,sourceId,c) || http!=routes.forAccount(a.id))
                return result(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED);
            var read=client.read(http,c.mediaId(),token);
            if(current(workspace,c.accountId(),context)==null || !currentCandidate(workspace,sourceId,c))
                return result(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED);
            if(read.state()==ThreadsAnalyticsClient.State.PROVIDER_REJECTED)
                blockGrant(context.grant(),read.state().name(),clock.instant());
            return read;
        } catch (Exception e) {
            // No exception message, raw token or provider body can reach the response.
            return result(ThreadsAnalyticsClient.State.GRANT_CHECK_REQUIRED);
        }
    }

    private boolean currentCandidate(UUID workspace, UUID sourceId, Candidate c) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 " + PUBLISHED_FROM
                + " AND j.id=? AND a.id=? AND j.external_post_id=?)",Boolean.class,
                workspace,sourceId,c.jobId(),c.accountId(),c.mediaId()));
    }

    private SocialAccount current(UUID workspace, UUID account, Context context) {
        var a=accounts.findByIdAndWorkspaceIdAndPlatform(account,workspace,"THREADS").orElse(null);
        if(a==null || !apps.mayUse(a.threadsOauthAppId)
                || !ThreadsReconnectIdentity.matches(a,context.grant().fingerprint())) return null;
        var e=availability.eligibility(workspace,a);
        return e.eligible() && e.provenIssuer() ? a : null;
    }

    private static ThreadsAnalyticsClient.Result result(ThreadsAnalyticsClient.State state) {
        return new ThreadsAnalyticsClient.Result(state,null);
    }

    private synchronized Entry entry(Key key, Instant now) {
        Entry e=cache.get(key);
        if(e!=null && !now.isBefore(e.expiresAt())) { cache.remove(key); return null; }
        return e;
    }
    private synchronized Hold hold(GrantKey key, Instant now) {
        Hold h=holds.get(key);
        if(h!=null && !now.isBefore(h.until())) { holds.remove(key); return null; }
        return h;
    }
    private synchronized void blockGrant(GrantKey key, String reason, Instant now) {
        cache.keySet().removeIf(k->k.grant().equals(key));
        holds.entrySet().removeIf(e->!now.isBefore(e.getValue().until()));
        if(!holds.containsKey(key) && holds.size()>=CACHE_CAP) holds.remove(holds.keySet().iterator().next());
        holds.put(key,new Hold(reason,now.plusSeconds(FAILURE_TTL)));
    }
    private synchronized void put(Key key, ThreadsAnalyticsClient.Result result, Instant now) {
        cache.entrySet().removeIf(e->!now.isBefore(e.getValue().expiresAt()));
        if(!cache.containsKey(key) && cache.size()>=CACHE_CAP) cache.remove(cache.keySet().iterator().next());
        cache.put(key,new Entry(result,now,now.plusSeconds(result.state()==ThreadsAnalyticsClient.State.OK?SUCCESS_TTL:FAILURE_TTL)));
    }
}
