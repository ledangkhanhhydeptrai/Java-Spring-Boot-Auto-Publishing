package com.socialhub.threads;

import java.util.UUID;
import java.time.OffsetDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** Records a provider rejection for the exact connection used. Never changes jobs. */
final class ThreadsAccountHealth {
    private static final Logger log = LoggerFactory.getLogger(ThreadsAccountHealth.class);
    private ThreadsAccountHealth() { }

    static String classify(int http, String code) {
        if (http == 401 || "190".equals(code)) return "AUTH_INVALID";
        if (http == 403) return "ACCESS_DENIED";
        return null;
    }

    static String numeric(String value) {
        return value != null && value.matches("[0-9]{1,20}") ? value : null;
    }

    // Serialize with OAuth updates to the same account; stale responses cannot poison a new token.
    static final String REJECT_SQL = """
        INSERT INTO threads_account_health_alerts(account_id,state,http_status,provider_code,provider_subcode,changed_at)
        SELECT id,?,?,?, ?,clock_timestamp() FROM social_accounts
        WHERE id=? AND platform='THREADS' AND status='CONNECTED'
          AND last_connected_at IS NOT DISTINCT FROM CAST(? AS timestamptz)
          AND access_token_encrypted=?
        FOR UPDATE
        ON CONFLICT(account_id) DO UPDATE SET state=excluded.state,http_status=excluded.http_status,
            provider_code=excluded.provider_code,provider_subcode=excluded.provider_subcode,changed_at=clock_timestamp()
        WHERE threads_account_health_alerts.state IS DISTINCT FROM excluded.state
           OR threads_account_health_alerts.changed_at < CAST(? AS timestamptz)
        """;

    static void rejected(JdbcTemplate db, UUID account, OffsetDateTime connectedAt, String encryptedToken,
                         int http, String code, String subcode) {
        String state = classify(http, code);
        if (state == null || encryptedToken == null || encryptedToken.isBlank()) return;
        try {
            db.update(REJECT_SQL, state,http,numeric(code),numeric(subcode),account,connectedAt,encryptedToken,connectedAt);
        } catch (RuntimeException ex) {
            log.warn("[THREADS HEALTH] alert storage failed accountId={} type={}",account,ex.getClass().getSimpleName());
        }
    }
}
