package com.socialhub.threads;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** Observational only: never changes account authorization or job state. */
final class ThreadsAccountHealth {
    private static final Logger log = LoggerFactory.getLogger(ThreadsAccountHealth.class);
    private ThreadsAccountHealth() { }

    static String classify(int http, String code) {
        if (http == 401 || "190".equals(code)) return "AUTH_INVALID";
        if (http == 403) return "ACCESS_DENIED";
        return null;
    }

    private static String numeric(String value) {
        return value != null && value.matches("[0-9]{1,20}") ? value : null;
    }

    static void rejected(JdbcTemplate db, UUID account, int http, String code, String subcode) {
        String state = classify(http, code);
        if (state == null) return;
        try {
            db.update("""
                INSERT INTO threads_account_health_alerts(account_id,state,http_status,provider_code,provider_subcode)
                SELECT id,?,?,?,? FROM social_accounts WHERE id=? AND platform='THREADS' AND status='CONNECTED'
                ON CONFLICT(account_id) DO UPDATE SET state=excluded.state,http_status=excluded.http_status,
                    provider_code=excluded.provider_code,provider_subcode=excluded.provider_subcode,changed_at=now()
                WHERE threads_account_health_alerts.state IS DISTINCT FROM excluded.state
                """, state,http,numeric(code),numeric(subcode),account);
        } catch (RuntimeException ex) {
            log.warn("[THREADS HEALTH] alert storage failed accountId={} type={}",account,ex.getClass().getSimpleName());
        }
    }

    static void recovered(JdbcTemplate db, UUID account) {
        try {
            db.update("""
                UPDATE threads_account_health_alerts SET state='RECOVERED',http_status=NULL,
                    provider_code=NULL,provider_subcode=NULL,changed_at=now()
                WHERE account_id=? AND state IN ('AUTH_INVALID','ACCESS_DENIED')
                """, account);
        } catch (RuntimeException ex) {
            log.warn("[THREADS HEALTH] recovery storage failed accountId={} type={}",account,ex.getClass().getSimpleName());
        }
    }
}
