package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Actual alert SQL against isolated temporary fixtures. No account or provider access. */
class ThreadsHealthGatePostgresTest {
    @Test void exactConnectionAndIncidentMustMatchBeforeRecovery() throws Exception {
        String url = System.getenv("TEST_DB_URL");
        assumeTrue(url != null && url.matches("^jdbc:postgresql://[^/?#]+/socialhub_test(?:\\?.*)?$"));
        try (Connection c = DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try {
                try (var st = c.createStatement()) {
                    st.execute("CREATE TEMP TABLE social_accounts(id uuid PRIMARY KEY,platform text,status text,external_account_id text,access_token_encrypted text,last_connected_at timestamptz,token_expires_at timestamptz) ON COMMIT DROP");
                    st.execute("CREATE TEMP TABLE threads_account_health_alerts(account_id uuid PRIMARY KEY,state text,http_status int,provider_code text,provider_subcode text,changed_at timestamptz) ON COMMIT DROP");
                }
                UUID target = UUID.randomUUID(), other = UUID.randomUUID();
                OffsetDateTime old = OffsetDateTime.parse("2025-01-01T00:00:00Z");
                OffsetDateTime incident = old.plusDays(1), reconnect = old.plusDays(2);
                assertEquals(1,update(c,"INSERT INTO social_accounts VALUES (?,'THREADS','CONNECTED','123','old',?,now()+interval '1 day')",target,old));
                assertEquals(1,update(c,"INSERT INTO social_accounts VALUES (?,'THREADS','CONNECTED','456','other',?,now()+interval '1 day')",other,old));
                assertEquals(1,update(c,ThreadsAccountHealth.REJECT_SQL,"AUTH_INVALID",401,"190","0",target,old,"old",old));
                assertEquals(0,update(c,ThreadsAccountHealth.REJECT_SQL,"AUTH_INVALID",401,"190","0",target,old,"old",old),"Duplicate alert is not refreshed");
                update(c,"UPDATE threads_account_health_alerts SET changed_at=? WHERE account_id=?",incident,target);
                update(c,"UPDATE social_accounts SET access_token_encrypted='new',last_connected_at=? WHERE id=?",reconnect,target);
                assertTrue(blocked(c,target));
                assertFalse(blocked(c,other));
                assertEquals(0,update(c,ThreadsAccountHealth.REJECT_SQL,"AUTH_INVALID",401,"190","0",target,old,"old",old),"Stale OAuth response ignored");
                assertEquals(0,update(c,ThreadsHealthRecoveryWorker.RECOVER_SQL,target,"123","old",old,incident,"AUTH_INVALID"));
                assertEquals(0,update(c,ThreadsHealthRecoveryWorker.RECOVER_SQL,target,"123","new",reconnect,incident.minusSeconds(1),"AUTH_INVALID"));
                assertTrue(blocked(c,target));
                var beforeReject = c.setSavepoint();
                assertEquals(1,update(c,ThreadsHealthRecoveryWorker.REJECT_SQL,target,"123","new",reconnect,
                    "AUTH_INVALID",401,"190","0",incident,"AUTH_INVALID"));
                assertEquals(0,update(c,ThreadsHealthRecoveryWorker.RECOVER_SQL,target,"123","new",reconnect,incident,"AUTH_INVALID"));
                assertTrue(blocked(c,target));
                c.rollback(beforeReject);
                c.releaseSavepoint(beforeReject);
                assertEquals(1,update(c,ThreadsHealthRecoveryWorker.RECOVER_SQL,target,"123","new",reconnect,incident,"AUTH_INVALID"));
                assertFalse(blocked(c,target));
                assertFalse(blocked(c,other));

                // Upgrade an ordinary ACCESS_DENIED hold to an activity restriction even
                // without a reconnect. The schema remains the existing V80 state constraint.
                assertEquals(1,update(c,ThreadsAccountHealth.REJECT_SQL,"ACCESS_DENIED",403,"200","0",target,reconnect,"new",reconnect));
                assertEquals(1,update(c,ThreadsAccountHealth.REJECT_SQL,"ACCESS_DENIED",400,"1","2207051",target,reconnect,"new",reconnect));
                assertEquals(0,update(c,ThreadsAccountHealth.REJECT_SQL,"ACCESS_DENIED",400,"1","2207051",target,reconnect,"new",reconnect));
                update(c,"UPDATE threads_account_health_alerts SET changed_at=? WHERE account_id=?",incident,target);
                assertEquals(0,update(c,ThreadsAccountHealth.REJECT_SQL,"AUTH_INVALID",401,"190","0",target,reconnect,"new",reconnect));
                assertEquals(0,update(c,ThreadsHealthRecoveryWorker.RECOVER_SQL,target,"123","new",reconnect,incident,"ACCESS_DENIED"));
                assertEquals(0,update(c,ThreadsHealthRecoveryWorker.REJECT_SQL,target,"123","new",reconnect,
                    "AUTH_INVALID",401,"190","0",incident,"ACCESS_DENIED"));
                assertTrue(blocked(c,target));
                assertFalse(blocked(c,other));
                try (var st=c.prepareStatement(ThreadsHealthRecoveryWorker.CANDIDATES_SQL);
                     var rows=st.executeQuery()) {
                    assertFalse(rows.next(),"Restriction is not a recovery candidate even after OAuth");
                }
            } finally { c.rollback(); }
        }
    }

    private static boolean blocked(Connection c, UUID id) throws Exception {
        try (var st=c.prepareStatement("SELECT EXISTS(SELECT 1 FROM threads_account_health_alerts WHERE account_id=? AND state IN ('AUTH_INVALID','ACCESS_DENIED'))")) {
            st.setObject(1,id);
            try (var rs=st.executeQuery()) { assertTrue(rs.next()); return rs.getBoolean(1); }
        }
    }

    private static int update(Connection c,String sql,Object... args) throws Exception {
        try (var st=c.prepareStatement(sql)) {
            for(int i=0;i<args.length;i++) st.setObject(i+1,args[i]);
            return st.executeUpdate();
        }
    }
}
