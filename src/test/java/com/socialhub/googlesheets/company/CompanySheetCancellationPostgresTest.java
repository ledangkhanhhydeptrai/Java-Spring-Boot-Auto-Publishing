package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import com.socialhub.threads.CompanyThreadsRetryPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/** Actual report and shared dispatcher predicate, using isolated temp tables only. */
class CompanySheetCancellationPostgresTest {
    @Test void terminalCancellationIsSeparateAndAmbiguousHistoryStillRequiresReview() throws Exception {
        String url = System.getenv("TEST_DB_URL");
        assumeTrue(url != null && url.matches("^jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/socialhub_test(?:\\?.*)?$"),
                "Use an isolated local socialhub_test database");
        try (Connection c = DriverManager.getConnection(url, System.getenv("TEST_DB_USERNAME"), System.getenv("TEST_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try {
                var db = new JdbcTemplate(new SingleConnectionDataSource(c, true));
                execute(c,
                    "CREATE TEMP TABLE company_sheet_sources(id uuid, workspace_id uuid, target_platform text, brand_name text, tab_gid int, priority int, desired_enabled boolean, created_at timestamptz, facebook_group_id uuid,archived_at timestamptz,republish_root_id uuid) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_draft_rows(source_id uuid, source_row_number int, post_id uuid, fingerprint text, hold_reason text) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_discovery(source_id uuid, auto_enabled boolean,last_state text,lease_until timestamptz,next_row int,last_scan_at timestamptz) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_dispatch_jobs(job_id uuid, source_id uuid, source_row_number int) ON COMMIT DROP",
                    "CREATE TEMP TABLE posts(id uuid, workspace_id uuid, status text, approval_status text) ON COMMIT DROP",
                    "CREATE TEMP TABLE publishing_jobs(id uuid,post_id uuid,social_account_id uuid,status text,published_at timestamptz,external_post_id text,published_url text,locked_until timestamptz,next_retry_at timestamptz,attempt_count int,last_error text,scheduled_at timestamptz,processing_started_at timestamptz) ON COMMIT DROP",
                    "CREATE TEMP TABLE publishing_attempts(publishing_job_id uuid,attempt_number int,status text,error_message text,started_at timestamptz,finished_at timestamptz) ON COMMIT DROP",
                    "CREATE TEMP TABLE publishing_reviews(publishing_job_id uuid) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_threads_parts(job_id uuid) ON COMMIT DROP",
                    "CREATE TEMP TABLE threads_restriction_retry_authorizations(job_id uuid) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_receipt_writeback(job_id uuid,source_id uuid,source_row_number int,state text,written_at timestamptz) ON COMMIT DROP",
                    "CREATE TEMP TABLE social_accounts(id uuid,platform text,workspace_id uuid,display_name text,status text) ON COMMIT DROP",
                    "CREATE TEMP TABLE group_publishing_tasks(id uuid,post_id uuid,facebook_group_id uuid,status text,published_at timestamptz,published_url text) ON COMMIT DROP",
                    "CREATE TEMP TABLE company_sheet_group_tasks(task_id uuid,source_id uuid,source_row_number int) ON COMMIT DROP",
                    "CREATE TEMP TABLE group_dispatch_inbox(task_id uuid,state text,result_code text) ON COMMIT DROP",
                    "CREATE TEMP TABLE group_unipile_task_accounts(task_id uuid,account_id text,workspace_id uuid) ON COMMIT DROP",
                    "CREATE TEMP TABLE group_unipile_accounts(account_id text,display_name text,paused boolean,provider_status text,workspace_id uuid) ON COMMIT DROP");
                UUID workspace=UUID.randomUUID(), source=UUID.randomUUID(), account=UUID.randomUUID();
                UUID post=UUID.randomUUID(), draft=UUID.randomUUID(), uncertain=UUID.randomUUID(), published=UUID.randomUUID();
                UUID job=UUID.randomUUID(), uncertainJob=UUID.randomUUID(), publishedJob=UUID.randomUUID();
                db.update("INSERT INTO company_sheet_sources VALUES (?,?, 'THREADS','TEST',1,1,true,now(),NULL)",source,workspace);
                db.update("INSERT INTO social_accounts VALUES (?,'THREADS',?,'Test','CONNECTED')",account,workspace);
                db.update("INSERT INTO posts VALUES (?,?,'READY','APPROVED'),(?,?,'DRAFT','NOT_SUBMITTED'),(?,?,'READY','APPROVED'),(?,?,'READY','APPROVED')",
                        post,workspace,draft,workspace,uncertain,workspace,published,workspace);
                db.update("INSERT INTO company_sheet_draft_rows VALUES (?,47,?,'a',NULL),(?,48,?,'b',NULL),(?,49,?,'c',NULL),(?,50,?,'d',NULL)",
                        source,post,source,draft,source,uncertain,source,published);
                db.update("INSERT INTO publishing_jobs VALUES (?,?,?,'CANCELLED',NULL,NULL,NULL,NULL,NULL,1,?,now(),now()),(?,?,?,'CANCELLED',NULL,NULL,NULL,NULL,NULL,1,'Uncertain outcome',now(),now()),(?,?,?,'PUBLISHED',now(),'123','https://threads.com/@example/post/A',NULL,NULL,1,NULL,now(),now())",
                        job,post,account,CompanyThreadsRetryPolicy.RESTRICTION_ERROR,uncertainJob,uncertain,account,publishedJob,published,account);
                db.update("INSERT INTO company_sheet_dispatch_jobs VALUES (?,?,47),(?,?,49),(?,?,50)",job,source,uncertainJob,source,publishedJob,source);
                db.update("INSERT INTO publishing_attempts VALUES (?,1,'FAILED',?,now(),now()),(?,1,'UNKNOWN','Uncertain outcome',now(),now())",
                        job,CompanyThreadsRetryPolicy.RESTRICTION_ERROR,uncertainJob);

                var access = mock(AccessService.class);
                var progress = new CompanySheetProgressService(db, access);
                var report=progress.report(workspace,"TEST");
                assertEquals(1,report.sources().size());
                var row=report.sources().getFirst();
                assertEquals(4,row.importedRows());
                assertEquals(1,row.drafts());
                assertEquals(1,row.published());
                assertEquals(1,row.cancelled());
                assertEquals(1,row.review());
                assertEquals(List.of(47),row.cancelledRows());
                assertEquals(List.of(new CompanySheetProgressService.RowIssue(49,"JOB_CANCELLED")),row.reviewRows());
                assertEquals(1,report.accounts().getFirst().cancelled());
                assertEquals(1,report.accounts().getFirst().review());
                assertTrue(progress.report(UUID.randomUUID(),"TEST").sources().isEmpty());
                assertTrue(progress.report(workspace,"Other").sources().isEmpty());

                assertTrue(safe(db,source,47));
                assertFalse(safe(db,source,48),"A new draft must not disappear");
                assertFalse(safe(db,source,49),"An uncertain cancellation must remain reviewable");
                assertFalse(safe(db,source,50),"Published is not cancelled");

                for (String mutation : new String[]{
                    "UPDATE publishing_jobs SET status='FAILED' WHERE id=?",
                    "UPDATE publishing_jobs SET status='PENDING' WHERE id=?",
                    "UPDATE publishing_jobs SET external_post_id='123' WHERE id=?",
                    "UPDATE publishing_jobs SET published_url='https://threads.com/@example/post/A' WHERE id=?",
                    "UPDATE publishing_jobs SET published_at=now() WHERE id=?",
                    "UPDATE publishing_jobs SET locked_until=now() WHERE id=?",
                    "UPDATE publishing_jobs SET next_retry_at=now() WHERE id=?",
                    "UPDATE publishing_jobs SET attempt_count=2 WHERE id=?",
                    "UPDATE publishing_jobs SET last_error='Unknown' WHERE id=?",
                    "UPDATE publishing_attempts SET status='UNKNOWN' WHERE publishing_job_id=?",
                    "UPDATE publishing_attempts SET finished_at=NULL WHERE publishing_job_id=?",
                    "UPDATE publishing_attempts SET error_message='Unknown' WHERE publishing_job_id=?",
                    "INSERT INTO publishing_attempts VALUES (?,2,'FAILED','other',now(),now())",
                    "INSERT INTO publishing_reviews VALUES (?)",
                    "INSERT INTO company_sheet_threads_parts VALUES (?)",
                    "INSERT INTO threads_restriction_retry_authorizations VALUES (?)",
                    "INSERT INTO company_sheet_receipt_writeback(job_id) VALUES (?)",
                    "DELETE FROM company_sheet_dispatch_jobs WHERE job_id=?"
                }) {
                    var save=c.setSavepoint();
                    db.update(mutation,job);
                    assertFalse(safe(db,source,47),mutation);
                    assertEquals(0,progress.report(workspace,"TEST").sources().getFirst().cancelled(),mutation);
                    c.rollback(save);
                    c.releaseSavepoint(save);
                }
                // Repeat the report after all rejected fixtures: history itself remains unchanged.
                assertEquals("CANCELLED",db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,job));
                assertEquals(1,progress.report(workspace,"TEST").sources().getFirst().cancelled());
            } finally {
                c.rollback();
            }
        }
    }

    private static boolean safe(JdbcTemplate db,UUID source,int row) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT
            """ + CompanySheetSafeCancellation.ROW_PREDICATE + """
            FROM company_sheet_draft_rows d JOIN company_sheet_sources s ON s.id=d.source_id
            WHERE d.source_id=? AND d.source_row_number=?
            """,Boolean.class,source,row));
    }

    private static void execute(Connection c,String... sql) throws Exception {
        try(var statement=c.createStatement()) {
            for(String command:sql) statement.execute(command);
        }
    }
}
