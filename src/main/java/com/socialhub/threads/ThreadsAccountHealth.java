package com.socialhub.threads;

import java.util.UUID;
import java.time.OffsetDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Records a provider rejection for the exact connection used. Never changes jobs.
 */
final class ThreadsAccountHealth {
    private static final Logger log = LoggerFactory.getLogger(ThreadsAccountHealth.class);

    private ThreadsAccountHealth() {
    }

    static final String ACTIVITY_RESTRICTION_SUBCODE = "2207051";

    static boolean activityRestricted(int http, String subcode) {
        return http >= 400 && http <= 599 && ACTIVITY_RESTRICTION_SUBCODE.equals(subcode);
    }

    static boolean restrictedIncident(String state, String subcode) {
        return "ACCESS_DENIED".equals(state) && ACTIVITY_RESTRICTION_SUBCODE.equals(subcode);
    }

    static String classify(int http, String code) {
        return classify(http, code, null);
    }

    static String classify(int http, String code, String subcode) {
        // Store under the existing ACCESS_DENIED constraint so all existing publish gates
        // enforce the hold. The API exposes ACTIVITY_RESTRICTED as a distinct view state.
        if (activityRestricted(http, subcode)) return "ACCESS_DENIED";
        if (http == 401 || "190".equals(code)) return "AUTH_INVALID";
        if (http == 403) return "ACCESS_DENIED";
        return null;
    }

    static String numeric(String value) {
        return value != null && value.matches("[0-9]{1,20}") ? value : null;
    }

    // Serialize with OAuth updates to the same account; stale responses cannot poison a new token.

    static final String REJECT_SQL = """
            INSERT INTO threads_account_health_alerts (
                account_id,
                state,
                http_status,
                provider_code,
                provider_subcode,
                changed_at
            )
            SELECT id, ?, ?, ?, ?, clock_timestamp()
            FROM social_accounts
            WHERE id=?
              AND platform='THREADS'
              AND status='CONNECTED'
              AND last_connected_at IS NOT DISTINCT FROM CAST(? AS timestamptz)
              AND access_token_encrypted=?
            FOR UPDATE
            ON CONFLICT(account_id) DO UPDATE SET
                state=excluded.state,
                http_status=excluded.http_status,
                provider_code=excluded.provider_code,
                provider_subcode=excluded.provider_subcode,
                changed_at=clock_timestamp()
            WHERE (
                excluded.state='ACCESS_DENIED'
                AND excluded.provider_subcode='2207051'
                AND (
                    threads_account_health_alerts.state
                        IS DISTINCT FROM 'ACCESS_DENIED'
                    OR threads_account_health_alerts.provider_subcode
                        IS DISTINCT FROM '2207051'
                )
            )
            OR (
                NOT (
                    threads_account_health_alerts.state='ACCESS_DENIED'
                    AND threads_account_health_alerts.provider_subcode
                        IS NOT DISTINCT FROM '2207051'
                )
                AND (
                    threads_account_health_alerts.state
                        IS DISTINCT FROM excluded.state
                    OR threads_account_health_alerts.changed_at
                        < CAST(? AS timestamptz)
                )
            )
            """;


    static void rejected(JdbcTemplate db, UUID account, OffsetDateTime connectedAt, String encryptedToken,
                         int http, String code, String subcode) {
        String state = classify(http, code, subcode);
        if (state == null || encryptedToken == null || encryptedToken.isBlank()) return;
        try {
            db.update(REJECT_SQL, state, http, numeric(code), numeric(subcode), account, connectedAt, encryptedToken, connectedAt);
        } catch (RuntimeException ex) {
            log.warn("[THREADS HEALTH] alert storage failed accountId={} type={}", account, ex.getClass().getSimpleName());
        }
    }
}
