package com.socialhub.threads;

import com.socialhub.maintenance.MaintenanceGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Verify old alerts only after a user has reauthorized the affected account. */
@Component
public class ThreadsHealthRecoveryWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ThreadsHealthRecoveryWorker.class);
    private static final long RETRY_NANOS = Duration.ofMinutes(15).toNanos();
    private final JdbcTemplate db;
    private final ThreadsPublishingService publishing;
    private final Map<UUID, Long> lastCheck = new HashMap<>();
    private Long rateLimitedAt;
    private volatile ScheduledExecutorService executor;

    @Value("${app.threads.health-recovery.enabled:true}") private boolean enabled = true;
    @Value("${app.threads.health-recovery.delay-ms:30000}") private long delay = 30000;

    public ThreadsHealthRecoveryWorker(JdbcTemplate db, ThreadsPublishingService publishing) {
        this.db = db;
        this.publishing = publishing;
    }

    static final String CANDIDATES_SQL = """
        SELECT a.id FROM social_accounts a JOIN threads_account_health_alerts h ON h.account_id=a.id
        WHERE a.platform='THREADS' AND a.status='CONNECTED'
          AND a.token_expires_at>now() AND a.external_account_id ~ '^[0-9]+$'
          AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
          AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')
          AND h.provider_subcode IS DISTINCT FROM '2207051'
          AND a.last_connected_at>h.changed_at
        ORDER BY h.changed_at,a.id
        """;

    static final String SNAPSHOT_SQL = """
        SELECT a.id,a.external_account_id,a.access_token_encrypted,a.last_connected_at,h.changed_at,h.state
        FROM social_accounts a JOIN threads_account_health_alerts h ON h.account_id=a.id
        WHERE a.id=? AND a.platform='THREADS' AND a.status='CONNECTED'
          AND a.token_expires_at>now() AND a.external_account_id ~ '^[0-9]+$'
          AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
          AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')
          AND h.provider_subcode IS DISTINCT FROM '2207051'
          AND a.last_connected_at>h.changed_at
        """;

    // A quota GET or OAuth reauthorization is NOT proof an activity restriction was lifted.
    // Never verify/recover a 2207051 hold here, including a race with a new alert.
    // Compare the exact connection and incident observed before the GET.
    // A later rejection, reconnect, deletion, or expired token must not be cleared.
    private static final String LOCK_CONNECTION = """
        WITH current_connection AS MATERIALIZED (
            SELECT id,last_connected_at FROM social_accounts WHERE id=?
              AND platform='THREADS' AND status='CONNECTED' AND token_expires_at>now()
              AND external_account_id=? AND access_token_encrypted=? AND last_connected_at=?
            FOR UPDATE
        )
        """;

    static final String RECOVER_SQL = LOCK_CONNECTION + """
        UPDATE threads_account_health_alerts h
        SET state='RECOVERED',http_status=NULL,provider_code=NULL,provider_subcode=NULL,changed_at=clock_timestamp()
        FROM current_connection a WHERE h.account_id=a.id
          AND h.changed_at=? AND h.state=? AND a.last_connected_at>h.changed_at
          AND h.provider_subcode IS DISTINCT FROM '2207051'
        """;

    // A rejected new grant is itself a new incident. Keep the account blocked until another
    // explicit reauthorization, instead of polling a rejected token every 15 minutes.
    static final String REJECT_SQL = LOCK_CONNECTION + """
        UPDATE threads_account_health_alerts h
        SET state=?,http_status=?,provider_code=?,provider_subcode=?,changed_at=clock_timestamp()
        FROM current_connection a WHERE h.account_id=a.id
          AND h.changed_at=? AND h.state=? AND a.last_connected_at>h.changed_at
          AND h.provider_subcode IS DISTINCT FROM '2207051'
        """;

    // A class rather than a record avoids an automatically generated token-bearing toString().
    private static final class Snapshot {
        final UUID id;
        final String externalId, token, state;
        final OffsetDateTime connectedAt, incidentAt;
        Snapshot(UUID id, String externalId, String token, OffsetDateTime connectedAt,
                 OffsetDateTime incidentAt, String state) {
            this.id=id; this.externalId=externalId; this.token=token;
            this.connectedAt=connectedAt; this.incidentAt=incidentAt; this.state=state;
        }
    }

    @Override public synchronized void start() {
        if (!enabled || isRunning()) return;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "threads-health-recovery");
            t.setDaemon(true);
            return t;
        });
        long interval = Math.max(30000, delay);
        executor.scheduleWithFixedDelay(this::tick, interval, interval, TimeUnit.MILLISECONDS);
    }

    @Override public synchronized void stop() {
        if (executor != null) { executor.shutdownNow(); executor = null; }
    }

    @Override public boolean isRunning() {
        var current = executor;
        return current != null && !current.isShutdown();
    }

    private void tick() {
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) return;
            checkOne(System.nanoTime());
        } catch (RuntimeException e) {
            log.warn("[THREADS HEALTH] recovery check failed type={}", e.getClass().getSimpleName());
        }
    }

    void checkOne(long now) {
        if (rateLimitedAt != null && now-rateLimitedAt < RETRY_NANOS) return;
        lastCheck.entrySet().removeIf(entry -> now-entry.getValue() >= RETRY_NANOS);
        var ids = db.queryForList(CANDIDATES_SQL, UUID.class);
        for (UUID id : ids) {
            if (lastCheck.containsKey(id)) continue;
            lastCheck.put(id, now);
            var rows = db.query(SNAPSHOT_SQL, (rs,n) -> new Snapshot(
                rs.getObject("id",UUID.class), rs.getString("external_account_id"),
                rs.getString("access_token_encrypted"),rs.getObject("last_connected_at",OffsetDateTime.class),
                rs.getObject("changed_at",OffsetDateTime.class),rs.getString("state")),id);
            if (rows.size()!=1) return;
            Snapshot a = rows.getFirst();
            var result = publishing.verifyReauthorizedHealth(a.id,a.externalId,a.token);
            var outcome = result.outcome();
            if (Thread.currentThread().isInterrupted()) return;
            if (outcome == ThreadsPublishingService.HealthAccess.RATE_LIMITED) rateLimitedAt=now;
            if (outcome == ThreadsPublishingService.HealthAccess.AUTH_REJECTED) {
                String state = ThreadsAccountHealth.classify(result.http(),result.code(),result.subcode());
                if (state != null) db.update(REJECT_SQL,a.id,a.externalId,a.token,a.connectedAt,
                    state,result.http(),result.code(),result.subcode(),a.incidentAt,a.state);
            } else if (outcome == ThreadsPublishingService.HealthAccess.VERIFIED) {
                int changed = db.update(RECOVER_SQL,a.id,a.externalId,a.token,a.connectedAt,a.incidentAt,a.state);
                if (changed == 1) log.info("[THREADS HEALTH] reauthorization verified accountId={}",a.id);
            }
            return;
        }
    }
}
