package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** PostgreSQL predicate test, isolated temp tables only; no real account or publication. */
class CompanySheetDeferredPermalinkTest {
    @Test void onlyCertainPublishedMappedReceiptsWithCurrentAuthIncidentAreDeferred() throws Exception {
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null && url.matches("^jdbc:postgresql://[^/?#]+/socialhub_test(?:\\?.*)?$"));
        try (var connection=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))) {
            connection.setAutoCommit(false);
            try {
                execute(connection,
                    "CREATE TEMP TABLE company_sheet_sources(id text, workspace_id text, target_platform text) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_draft_rows(source_id text, source_row_number int, post_id text) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_dispatch_jobs(job_id text, source_id text, source_row_number int) ON COMMIT DROP",
                    "CREATE TEMP TABLE publishing_jobs(id text, post_id text, social_account_id text, status text, published_at timestamptz, external_post_id text, published_url text, locked_until timestamptz, next_retry_at timestamptz, attempt_count int) ON COMMIT DROP",
                    "CREATE TEMP TABLE posts(id text, workspace_id text) ON COMMIT DROP",
                    "CREATE TEMP TABLE group_publishing_tasks(post_id text) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_receipt_writeback(job_id text,source_id text,source_row_number int) ON COMMIT DROP",
                    "CREATE TEMP TABLE publishing_attempts(publishing_job_id text, attempt_number int,status text,started_at timestamptz,finished_at timestamptz) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_threads_parts(job_id text,state text) ON COMMIT DROP",
                    "CREATE TEMP TABLE social_accounts(id text,platform text,workspace_id text,last_connected_at timestamptz,status text,token_expires_at timestamptz,access_token_encrypted text) ON COMMIT DROP",
                    "CREATE TEMP TABLE threads_account_health_alerts(account_id text,state text,changed_at timestamptz) ON COMMIT DROP",
                    "INSERT INTO company_sheet_sources VALUES ('s','w','THREADS')",
                    "INSERT INTO company_sheet_draft_rows VALUES ('s',250,'p'),('s',251,'draft')",
                    "INSERT INTO company_sheet_dispatch_jobs VALUES ('j','s',250)",
                    "INSERT INTO publishing_jobs VALUES ('j','p','a','PUBLISHED',now(),'123',NULL,NULL,NULL,1)",
                    "INSERT INTO posts VALUES ('p','w'),('draft','w')",
                    "INSERT INTO publishing_attempts VALUES ('j',1,'SUCCESS',now(),now())",
                    "INSERT INTO social_accounts VALUES ('a','THREADS','w',now()-interval '1 day','CONNECTED',now()+interval '1 day','test')",
                    "INSERT INTO threads_account_health_alerts VALUES ('a','AUTH_INVALID',now())");
                assertTrue(deferred(connection,250));
                assertFalse(deferred(connection,251),"Independent draft must not disappear");
                for (String mutation : new String[]{
                    "UPDATE publishing_jobs SET status='NEEDS_REVIEW'",
                    "UPDATE publishing_jobs SET status='PENDING'",
                    "UPDATE publishing_jobs SET status='PROCESSING'",
                    "UPDATE publishing_jobs SET external_post_id=NULL",
                    "UPDATE publishing_jobs SET published_url='https://threads.com/@a/post/A'",
                    "UPDATE publishing_jobs SET next_retry_at=now()",
                    "UPDATE publishing_jobs SET locked_until=now()",
                    "UPDATE publishing_jobs SET attempt_count=2",
                    "UPDATE publishing_attempts SET status='UNKNOWN'",
                    "UPDATE publishing_attempts SET finished_at=NULL",
                    "UPDATE company_sheet_dispatch_jobs SET job_id='other'",
                    "INSERT INTO publishing_jobs(id,post_id) VALUES ('other','p')",
                    "INSERT INTO group_publishing_tasks VALUES ('p')",
                    "INSERT INTO company_sheet_receipt_writeback VALUES ('j','s',250)",
                    "INSERT INTO company_sheet_threads_parts VALUES ('j','PENDING')",
                    "UPDATE threads_account_health_alerts SET state='RECOVERED'",
                    "UPDATE social_accounts SET workspace_id='other'",
                    "UPDATE company_sheet_sources SET target_platform='FACEBOOK_PAGE'"
                }) {
                    var save=connection.setSavepoint();
                    execute(connection,mutation);
                    assertFalse(deferred(connection,250),mutation);
                    connection.rollback(save);
                    connection.releaseSavepoint(save);
                }
                assertTrue(deferred(connection,250));
                var reconnect = connection.setSavepoint();
                execute(connection,"UPDATE social_accounts SET last_connected_at=now()+interval '1 second'");
                assertTrue(deferred(connection,250),"OAuth alone must not clear the alert");
                execute(connection,"UPDATE threads_account_health_alerts SET state='RECOVERED'");
                assertFalse(deferred(connection,250),"Only verified recovery clears the hold");
                connection.rollback(reconnect);
                connection.releaseSavepoint(reconnect);
                // No incident is needed when the persisted connection itself is unavailable.
                execute(connection,"UPDATE threads_account_health_alerts SET state='RECOVERED'",
                    "UPDATE social_accounts SET status='DISCONNECTED'");
                assertTrue(deferred(connection,250));
                execute(connection,"UPDATE publishing_jobs SET status='PENDING'");
                assertTrue(held(connection,250));
                assertFalse(held(connection,251));
                execute(connection,"UPDATE publishing_jobs SET status='PROCESSING'");
                assertFalse(held(connection,250),"In-flight jobs are never skipped");
                execute(connection,"UPDATE publishing_jobs SET status='NEEDS_REVIEW'");
                assertTrue(held(connection,250),"Uncertain result stays held, never retried");
                execute(connection,"UPDATE publishing_jobs SET locked_until=now()");
                assertFalse(held(connection,250),"Existing lease must keep the guard");
                execute(connection,"UPDATE publishing_jobs SET locked_until=NULL",
                    "UPDATE social_accounts SET status='CONNECTED'");
                assertFalse(held(connection,250),"Recovered identity returns to normal review flow");
            } finally { connection.rollback(); }
        }
    }
    private static void execute(Connection c,String... sql) throws Exception {
        try(var st=c.createStatement()){for(String statement:sql) st.execute(statement);}
    }
    private static boolean deferred(Connection c,int row) throws Exception {
        return selected(c,row,CompanySheetDeferredPermalink.PREDICATE);
    }
    private static boolean held(Connection c,int row) throws Exception {
        return selected(c,row,CompanySheetUnavailableAccount.HELD_JOB);
    }
    private static boolean selected(Connection c,int row,String predicate) throws Exception {
        try(var st=c.prepareStatement("""
            SELECT coalesce((
            """+predicate+"""
            ),false) FROM company_sheet_draft_rows d
            JOIN company_sheet_sources s ON s.id=d.source_id
            LEFT JOIN publishing_jobs j ON j.post_id=d.post_id
            LEFT JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
            WHERE d.source_row_number=?
            """)){
            st.setInt(1,row);
            try(var rs=st.executeQuery()){assertTrue(rs.next());return rs.getBoolean(1);}
        }
    }
}
