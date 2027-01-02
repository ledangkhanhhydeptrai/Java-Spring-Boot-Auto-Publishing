package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import com.socialhub.threads.CompanyThreadsRetryPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.DriverManager;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real SQL/transaction integration; temp tables only, never modifies staging data. */
class CompanySheetCancelledRetryPostgresTest {
    @Test void requeuesOnlyTheProvenCancelledJobWithoutResumingSheet() throws Exception {
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null && url.matches("^jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/socialhub_test(?:\\?.*)?$"),
                "Use an isolated local socialhub_test database");
        try(var c=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))) {
            var ds=new SingleConnectionDataSource(c,true);
            var db=new JdbcTemplate(ds);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            tx.executeWithoutResult(st->{
                try {
                    for(String ddl:new String[]{
                        "CREATE TEMP TABLE company_sheet_sources(id uuid,workspace_id uuid,target_platform text,spreadsheet_id text,tab_gid int,desired_enabled boolean,archived_at timestamptz,republish_root_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_discovery(source_id uuid,actor_user_id uuid,lease_token uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_dispatch_status(source_id uuid,live_enabled boolean) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_draft_rows(source_id uuid,source_row_number int,post_id uuid,fingerprint text,hold_reason text,subject text) ON COMMIT DROP",
                        "CREATE TEMP TABLE posts(id uuid,workspace_id uuid,status text,approval_status text,content text,topic text) ON COMMIT DROP",
                        "CREATE TEMP TABLE publishing_jobs(id uuid,post_id uuid,social_account_id uuid,status text,published_at timestamptz,external_post_id text,published_url text,locked_until timestamptz,next_retry_at timestamptz,attempt_count int,last_error text,scheduled_at timestamptz,processing_started_at timestamptz) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_dispatch_jobs(job_id uuid,source_id uuid,source_row_number int,media_snapshot text) ON COMMIT DROP",
                        "CREATE TEMP TABLE social_accounts(id uuid,platform text,workspace_id uuid,status text,token_expires_at timestamptz,access_token_encrypted text,last_connected_at timestamptz) ON COMMIT DROP",
                        "CREATE TEMP TABLE threads_account_health_alerts(account_id uuid,state text,provider_subcode text,changed_at timestamptz) ON COMMIT DROP",
                        "CREATE TEMP TABLE publishing_attempts(publishing_job_id uuid,attempt_number int,status text,error_message text,started_at timestamptz,finished_at timestamptz) ON COMMIT DROP",
                        "CREATE TEMP TABLE threads_restriction_recoveries(id uuid,account_id uuid,incident_at timestamptz,verified_at timestamptz,verified_by uuid,verification_method text,evidence text) ON COMMIT DROP",
                        "CREATE TEMP TABLE workspace_members(workspace_id uuid,user_id uuid,role text) ON COMMIT DROP",
                        "CREATE TEMP TABLE post_media(id uuid,post_id uuid,media_type text,public_url text,display_order int) ON COMMIT DROP",
                        "CREATE TEMP TABLE group_publishing_tasks(post_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE publishing_reviews(publishing_job_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_threads_parts(job_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE threads_restriction_retry_authorizations(job_id uuid,attempt_number int,recovery_id uuid,authorized_at timestamptz DEFAULT now(),PRIMARY KEY(job_id,attempt_number)) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_receipt_writeback(job_id uuid,source_id uuid,source_row_number int) ON COMMIT DROP",
                        "CREATE TEMP TABLE company_sheet_failure_writeback(job_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE campaign_jobs(publishing_job_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE facebook_bulk_run_jobs(publishing_job_id uuid) ON COMMIT DROP",
                        "CREATE TEMP TABLE threads_sheet_auto_jobs(job_id uuid) ON COMMIT DROP"
                    }) db.execute(ddl);
                    UUID ws=UUID.randomUUID(),src=UUID.randomUUID(),actor=UUID.randomUUID(),account=UUID.randomUUID();
                    UUID job=UUID.randomUUID(),post=UUID.randomUUID(),rec=UUID.randomUUID(),otherJob=UUID.randomUUID(),otherPost=UUID.randomUUID();
                    db.update("INSERT INTO company_sheet_sources VALUES (?,?,'THREADS','testsheet',1,false)",src,ws);
                    db.update("INSERT INTO company_sheet_discovery VALUES (?,?,NULL)",src,actor);
                    db.update("INSERT INTO company_sheet_dispatch_status VALUES (?,false)",src);
                    db.update("INSERT INTO workspace_members VALUES (?,?,'ADMIN')",ws,actor);
                    db.update("INSERT INTO social_accounts VALUES (?,'THREADS',?,'CONNECTED',now()+interval '1 day','test',now()-interval '3 days')",account,ws);
                    db.update("INSERT INTO threads_account_health_alerts VALUES (?,'RECOVERED',NULL,now()-interval '1 hour')",account);
                    db.update("INSERT INTO threads_restriction_recoveries VALUES (?,?,now()-interval '2 days',now()-interval '2 hours',?,'OPERATOR_VERIFIED','test')",rec,account,actor);
                    db.update("INSERT INTO posts VALUES (?,?,'READY','APPROVED','Test',''),(?,?,'READY','APPROVED','Other','')",post,ws,otherPost,ws);
                    db.update("INSERT INTO company_sheet_draft_rows VALUES (?,47,?,'fp',NULL,NULL),(?,48,?,'other',NULL,NULL)",src,post,src,otherPost);
                    for(UUID id:new UUID[]{job,otherJob}){
                        db.update("INSERT INTO publishing_jobs VALUES (?,?,?,'CANCELLED',NULL,NULL,NULL,NULL,NULL,1,?,now(),NULL)",
                            id,id.equals(job)?post:otherPost,account,CompanyThreadsRetryPolicy.RESTRICTION_ERROR);
                        db.update("INSERT INTO publishing_attempts VALUES (?,1,'FAILED',?,now()-interval '2 days 1 minute',now()-interval '1 day 23 hours 59 minutes')",
                            id,CompanyThreadsRetryPolicy.RESTRICTION_ERROR);
                        db.update("INSERT INTO company_sheet_dispatch_jobs VALUES (?,?,?,'')",id,src,id.equals(job)?47:48);
                    }
                    assertEquals(1,eligible(db,ws,src,47));
                    assertEquals(0,eligible(db,UUID.randomUUID(),src,47));
                    for(String mutation:new String[]{
                        "UPDATE company_sheet_sources SET desired_enabled=true WHERE id=?",
                        "UPDATE company_sheet_dispatch_status SET live_enabled=true WHERE source_id=?",
                        "UPDATE company_sheet_discovery SET lease_token=gen_random_uuid() WHERE source_id=?",
                    }){
                        Object save=st.createSavepoint();
                        db.update(mutation,src);
                        assertEquals(0,eligible(db,ws,src,47),mutation);
                        st.rollbackToSavepoint(save);st.releaseSavepoint(save);
                    }
                    for(String mutation:new String[]{
                        "UPDATE threads_account_health_alerts SET state='ACCESS_DENIED' WHERE account_id=?",
                        "UPDATE social_accounts SET token_expires_at=now()-interval '1 second' WHERE id=?",
                        "UPDATE social_accounts SET last_connected_at=now() WHERE id=?",
                        "UPDATE threads_restriction_recoveries SET incident_at=now()-interval '3 days' WHERE account_id=?"
                    }){
                        Object save=st.createSavepoint();db.update(mutation,account);
                        assertEquals(0,eligible(db,ws,src,47),mutation);
                        st.rollbackToSavepoint(save);st.releaseSavepoint(save);
                    }
                    for(String mutation:new String[]{
                        "UPDATE publishing_jobs SET published_url='example' WHERE id=?",
                        "UPDATE publishing_attempts SET status='UNKNOWN' WHERE publishing_job_id=?",
                        "INSERT INTO company_sheet_receipt_writeback(job_id) VALUES (?)",
                        "INSERT INTO threads_restriction_retry_authorizations(job_id,attempt_number) VALUES (?,1)",
                        "UPDATE company_sheet_dispatch_jobs SET media_snapshot='changed' WHERE job_id=?"
                    }){
                        Object save=st.createSavepoint();db.update(mutation,job);
                        assertEquals(0,eligible(db,ws,src,47),mutation);
                        st.rollbackToSavepoint(save);st.releaseSavepoint(save);
                    }
                    var access=mock(AccessService.class);when(access.userId()).thenReturn(actor);
                    var guard=mock(CompanySheetDispatchGuard.class);when(guard.enabled()).thenReturn(true);
                    var service=new CompanySheetCancelledRetryService(db,access,tx,guard);
                    var result=service.retry(ws,src,47,true);
                    assertEquals(new CompanySheetCancelledRetryService.Result(src,47,job,"PENDING"),result);
                    verify(guard).verifyCancelledRetry(any(CompanySheetDispatchGuard.Row.class),eq(job),eq(""));
                    assertEquals("PENDING",db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,job));
                    assertEquals("CANCELLED",db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,otherJob));
                    assertEquals(account,db.queryForObject("SELECT social_account_id FROM publishing_jobs WHERE id=?",UUID.class,job));
                    assertEquals(1,db.queryForObject("SELECT attempt_count FROM publishing_jobs WHERE id=?",Integer.class,job));
                    assertEquals(1,db.queryForObject("SELECT count(*)::int FROM publishing_attempts WHERE publishing_job_id=?",Integer.class,job));
                    assertEquals(1,db.queryForObject("SELECT count(*)::int FROM threads_restriction_retry_authorizations WHERE job_id=?",Integer.class,job));
                    assertEquals(rec,db.queryForObject("SELECT recovery_id FROM threads_restriction_retry_authorizations WHERE job_id=?",UUID.class,job));
                    assertFalse(db.queryForObject("SELECT desired_enabled FROM company_sheet_sources WHERE id=?",Boolean.class,src));
                    assertFalse(db.queryForObject("SELECT live_enabled FROM company_sheet_dispatch_status WHERE source_id=?",Boolean.class,src));
                    // Simulate arrival of the retry due time in this outer test transaction.
                    db.update("UPDATE publishing_jobs SET next_retry_at=now() WHERE id=?",job);
                    assertTrue(db.queryForObject("SELECT ("+CompanyThreadsRetryPolicy.RESTRICTION_AUTHORIZED+
                        ") FROM publishing_jobs j WHERE j.id=?",Boolean.class,job));
                    assertEquals(0,eligible(db,ws,src,47),"Cannot authorize twice");
                    assertEquals(1,eligible(db,ws,src,48),"Other cancelled job untouched");
                } finally { st.setRollbackOnly(); }
            });
        }
    }

    private static int eligible(JdbcTemplate db,UUID workspace,UUID source,int row){
        return db.query(CompanySheetCancelledRetryService.SELECT,(rs,n)->rs.getObject(13,UUID.class),workspace,source,row).size();
    }
}
