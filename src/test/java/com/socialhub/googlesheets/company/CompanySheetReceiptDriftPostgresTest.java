package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static com.socialhub.googlesheets.company.CompanySheetDraftRules.Decision.ALREADY_IMPORTED;
import static com.socialhub.googlesheets.company.CompanySheetRows.Reason.ELIGIBLE;
import static com.socialhub.googlesheets.company.CompanySheetReceiptDriftTest.finding;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real production enqueue SQL, temporary local fixtures only, rolled back. */
class CompanySheetReceiptDriftPostgresTest {
    @Test void exactScopeAndReceiptRequiredAndJobHistoryUnchanged() throws Exception {
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null&&url.matches("^jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/socialhub_test(?:\\?.*)?$"),
                "Use isolated local socialhub_test");
        try(var c=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try {
                try(var st=c.createStatement()) {
                    for(String sql:List.of(
                        "CREATE TEMP TABLE company_sheet_sources(id uuid PRIMARY KEY,workspace_id uuid,target_platform text,desired_enabled boolean) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_discovery(source_id uuid PRIMARY KEY,actor_user_id uuid,auto_enabled boolean,lease_token uuid,lease_until timestamptz) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_draft_rows(source_id uuid,source_row_number int,post_id uuid,hold_reason text,PRIMARY KEY(source_id,source_row_number)) ON COMMIT DROP",
                        "CREATE TEMP TABLE posts(id uuid PRIMARY KEY,workspace_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE publishing_jobs(id uuid PRIMARY KEY,post_id uuid,social_account_id uuid,status text,published_at timestamptz,external_post_id text,published_url text) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_dispatch_jobs(job_id uuid PRIMARY KEY,source_id uuid,source_row_number int) ON COMMIT DROP",
                        "CREATE TEMP TABLE social_accounts(id uuid PRIMARY KEY,workspace_id uuid,platform text) ON COMMIT DROP",
                        "CREATE TEMP TABLE group_publishing_tasks(post_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_receipt_writeback(source_id uuid,source_row_number int,job_id uuid,state text,attempts int,next_due_at timestamptz,written_at timestamptz,updated_at timestamptz,PRIMARY KEY(source_id,source_row_number),CHECK((state='WRITTEN')=(written_at IS NOT NULL))) ON COMMIT DROP"
                    )) st.execute(sql);
                }
                var db=new JdbcTemplate(new SingleConnectionDataSource(c,true));
                UUID workspace=UUID.randomUUID(), actor=UUID.randomUUID(), claim=UUID.randomUUID();
                UUID source=UUID.randomUUID(), otherSource=UUID.randomUUID(), account=UUID.randomUUID();
                UUID job=UUID.randomUUID(), otherJob=UUID.randomUUID(), cancelledJob=UUID.randomUUID();
                UUID post=UUID.randomUUID(), otherPost=UUID.randomUUID(), cancelledPost=UUID.randomUUID();
                OffsetDateTime claimedAt=db.queryForObject("SELECT now()",OffsetDateTime.class);
                assertNotNull(claimedAt);
                db.update("INSERT INTO company_sheet_sources VALUES (?,?,'THREADS',true),(?,?,'THREADS',true)",source,workspace,otherSource,workspace);
                db.update("INSERT INTO company_sheet_discovery VALUES (?,?,true,?,now()+interval '20 minutes'),(?,?,true,?,now()+interval '20 minutes')",
                        source,actor,claim,otherSource,actor,claim);
                db.update("INSERT INTO social_accounts VALUES (?,?,'THREADS')",account,workspace);
                db.update("INSERT INTO posts VALUES (?,?),(?,?),(?,?)",post,workspace,otherPost,workspace,cancelledPost,workspace);
                db.update("INSERT INTO company_sheet_draft_rows VALUES (?,22,?,NULL),(?,22,?,NULL),(?,47,?,NULL)",
                        source,post,otherSource,otherPost,source,cancelledPost);
                db.update("""
                    INSERT INTO publishing_jobs VALUES
                    (?,?,?,'PUBLISHED',now(),'123','https://threads.com/@test/post/a'),
                    (?,?,?,'PUBLISHED',now(),'456','https://threads.com/@test/post/b'),
                    (?,?,?,'CANCELLED',NULL,NULL,NULL)
                    """,job,post,account,otherJob,otherPost,account,cancelledJob,cancelledPost,account);
                db.update("INSERT INTO company_sheet_dispatch_jobs VALUES (?,?,22),(?,?,22),(?,?,47)",job,source,otherJob,otherSource,cancelledJob,source);
                db.update("""
                    INSERT INTO company_sheet_receipt_writeback VALUES
                    (?,22,?,'WRITTEN',3,now(),now()-interval '1 day',now()-interval '1 day'),
                    (?,22,?,'WRITTEN',3,now(),now()-interval '1 day',now()-interval '1 day')
                    """,source,job,otherSource,otherJob);
                var findings=List.of(finding(22,ALREADY_IMPORTED,ELIGIBLE),finding(47,ALREADY_IMPORTED,ELIGIBLE));
                assertEquals(0,CompanySheetReceiptDrift.enqueue(db,UUID.randomUUID(),source,actor,claim,claimedAt,findings));
                assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,UUID.randomUUID(),claim,claimedAt,findings));
                assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,UUID.randomUUID(),claimedAt,findings));

                String[] blockers={
                    "UPDATE company_sheet_sources SET desired_enabled=false WHERE id=?",
                    "UPDATE company_sheet_discovery SET auto_enabled=false WHERE source_id=?",
                    "UPDATE company_sheet_discovery SET lease_until=now()-interval '1 second' WHERE source_id=?",
                    "UPDATE company_sheet_draft_rows SET hold_reason='ACCOUNT_DELETED_PUBLISHED' WHERE source_id=?",
                    "UPDATE company_sheet_receipt_writeback SET updated_at=now()+interval '1 second' WHERE source_id=?",
                    "UPDATE company_sheet_receipt_writeback SET state='REVIEW',written_at=NULL WHERE source_id=?",
                    "UPDATE company_sheet_receipt_writeback SET job_id='00000000-0000-0000-0000-000000000001'::uuid WHERE source_id=?"
                };
                for(String blocker:blockers) {
                    var save=c.setSavepoint();
                    db.update(blocker,source);
                    assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings),blocker);
                    c.rollback(save);
                    c.releaseSavepoint(save);
                }
                for(String blocker:List.of(
                        "UPDATE publishing_jobs SET status='FAILED' WHERE id=?",
                        "UPDATE publishing_jobs SET status='CANCELLED' WHERE id=?",
                        "UPDATE publishing_jobs SET published_at=NULL WHERE id=?",
                        "UPDATE publishing_jobs SET external_post_id='' WHERE id=?",
                        "UPDATE publishing_jobs SET published_url=NULL WHERE id=?",
                        "DELETE FROM company_sheet_dispatch_jobs WHERE job_id=?")) {
                    var save=c.setSavepoint();
                    db.update(blocker,job);
                    assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings),blocker);
                    c.rollback(save);
                    c.releaseSavepoint(save);
                }
                var save=c.setSavepoint();
                db.update("INSERT INTO publishing_jobs VALUES (?,?,?,'FAILED',NULL,NULL,NULL)",UUID.randomUUID(),post,account);
                assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings),"Ambiguous job history");
                c.rollback(save);
                c.releaseSavepoint(save);
                save=c.setSavepoint();
                db.update("INSERT INTO group_publishing_tasks VALUES (?)",post);
                assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings),"Ambiguous group history");
                c.rollback(save);
                c.releaseSavepoint(save);

                assertEquals(1,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings));
                assertEquals("RETRY",db.queryForObject("SELECT state FROM company_sheet_receipt_writeback WHERE source_id=? AND source_row_number=22",String.class,source));
                assertNull(db.queryForObject("SELECT written_at FROM company_sheet_receipt_writeback WHERE source_id=? AND source_row_number=22",OffsetDateTime.class,source));
                assertEquals(3,db.queryForObject("SELECT attempts FROM company_sheet_receipt_writeback WHERE source_id=? AND source_row_number=22",Integer.class,source));
                assertEquals("WRITTEN",db.queryForObject("SELECT state FROM company_sheet_receipt_writeback WHERE source_id=? AND source_row_number=22",String.class,otherSource));
                assertEquals(0,CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings),"Idempotent");
                assertEquals(0,db.queryForObject("SELECT count(*) FROM company_sheet_receipt_writeback WHERE job_id=?",Integer.class,cancelledJob));
                assertEquals("PUBLISHED",db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,job));
                assertEquals("CANCELLED",db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,cancelledJob));
                assertEquals(3,db.queryForObject("SELECT count(*) FROM publishing_jobs",Integer.class));
            } finally {
                c.rollback();
            }
        }
    }
}
