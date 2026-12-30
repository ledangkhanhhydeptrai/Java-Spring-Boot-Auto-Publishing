package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the actual production SQL predicates against PostgreSQL TEMP tables with
 * search_path isolated from public. No persistent fixture or production data.
 * Opt-in: TEST_DB_URL=jdbc:postgresql://127.0.0.1:55499/socialhub_test.
 */
class CompanyThreadsTerminalRecoveryPostgresTest {
    @Test void terminalRecoverySqlMatrix() throws SQLException {
        String url=System.getenv("TEST_DB_URL");
        assumeTrue(url!=null,"isolated PostgreSQL fixture not configured");
        assertEquals("jdbc:postgresql://127.0.0.1:55499/socialhub_test",url);
        try(Connection c=DriverManager.getConnection(url,System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"))) {
            c.setAutoCommit(false);
            try {
                exec(c,"SET LOCAL search_path=pg_temp,pg_catalog");
                schema(c);
                for(String media:List.of("IMAGE","VIDEO","REEL")) {
                    var save=c.setSavepoint();
                    UUID job=fixture(c,media);
                    assertTrue(eligible(c,job),media);
                    assertFalse(authorized(c,job),"no review or authorization");
                    authorize(c,job);
                    assertTrue(authorized(c,job),media+" pending #4");
                    exec(c,"UPDATE publishing_jobs SET status='PROCESSING',attempt_count=4,next_retry_at=NULL,locked_until=now()+interval '5 minutes'");
                    assertFalse(authorized(c,job),"no fourth attempt row");
                    exec(c,"INSERT INTO publishing_attempts VALUES (?,4,'PROCESSING',NULL,now(),NULL)",job);
                    assertTrue(authorized(c,job),"processing #4");
                    exec(c,"UPDATE publishing_attempts SET status='FAILED',finished_at=now() WHERE attempt_number=4");
                    exec(c,"UPDATE publishing_jobs SET status='FAILED',locked_until=NULL,last_error=?",CompanyThreadsRetryPolicy.TERMINAL_ERROR);
                    assertFalse(eligible(c,job),"no fifth attempt");
                    assertFalse(authorized(c,job));
                    c.rollback(save);
                }
                for(String mutation:List.of(
                    "UPDATE publishing_attempts SET status='UNKNOWN' WHERE attempt_number=2",
                    "UPDATE publishing_attempts SET status='SUCCESS' WHERE attempt_number=1",
                    "UPDATE publishing_attempts SET error_message='unproven' WHERE attempt_number=1",
                    "UPDATE publishing_attempts SET finished_at=NULL WHERE attempt_number=3",
                    "UPDATE publishing_attempts SET finished_at=started_at-interval '1 second' WHERE attempt_number=3",
                    "DELETE FROM publishing_attempts WHERE attempt_number=2",
                    "UPDATE publishing_jobs SET external_post_id='123'",
                    "UPDATE publishing_jobs SET published_at=now()",
                    "UPDATE publishing_jobs SET published_url='https://example.invalid'",
                    "INSERT INTO company_sheet_threads_parts SELECT id FROM publishing_jobs",
                    "INSERT INTO company_sheet_receipt_writeback SELECT job_id,source_id,source_row_number FROM company_sheet_dispatch_jobs",
                    "INSERT INTO company_sheet_receipt_writeback SELECT gen_random_uuid(),source_id,source_row_number FROM company_sheet_dispatch_jobs",
                    "INSERT INTO post_media SELECT gen_random_uuid(),post_id,media_type,public_url,2 FROM post_media",
                    "UPDATE post_media SET media_type='TEXT'",
                    "UPDATE post_media SET public_url='https://example.invalid'",
                    "UPDATE company_sheet_dispatch_jobs SET media_snapshot='changed'",
                    "UPDATE company_sheet_draft_rows SET hold_reason='REVIEW'",
                    "UPDATE posts SET approval_status='NOT_SUBMITTED'",
                    "UPDATE company_sheet_sources SET target_platform='FACEBOOK_PAGE'",
                    "UPDATE social_accounts SET workspace_id=gen_random_uuid()",
                    "INSERT INTO publishing_jobs SELECT gen_random_uuid(),post_id,social_account_id,'PENDING',0,NULL,NULL,NULL,NULL,NULL,NULL FROM publishing_jobs",
                    "INSERT INTO group_publishing_tasks SELECT post_id FROM publishing_jobs",
                    "INSERT INTO campaign_jobs SELECT id FROM publishing_jobs",
                    "INSERT INTO facebook_bulk_run_jobs SELECT id FROM publishing_jobs",
                    "INSERT INTO threads_sheet_auto_jobs SELECT id FROM publishing_jobs",
                    "INSERT INTO publishing_reviews SELECT id,gen_random_uuid(),1,'CONFIRM_NOT_PUBLISHED','x','x',NULL,NULL,now() FROM publishing_jobs")) {
                    var save=c.setSavepoint();
                    UUID job=fixture(c,"VIDEO");
                    exec(c,mutation);
                    assertFalse(eligible(c,job),mutation);
                    c.rollback(save);
                }
                for(String mutation:List.of(
                    "UPDATE workspace_members SET role='MEMBER'",
                    "DELETE FROM workspace_members",
                    "UPDATE publishing_reviews SET evidence=' '",
                    "UPDATE publishing_reviews SET note=' '",
                    "UPDATE publishing_reviews SET attempt_number=2",
                    "UPDATE publishing_reviews SET created_at=now()-interval '1 day'",
                    "UPDATE publishing_jobs SET next_retry_at=now()+interval '1 minute'",
                    "UPDATE publishing_jobs SET locked_until=now()+interval '1 minute'",
                    "UPDATE publishing_jobs SET attempt_count=4",
                    "UPDATE publishing_jobs SET last_error='changed'",
                    "UPDATE company_sheet_dispatch_jobs SET media_snapshot='changed'",
                    "INSERT INTO publishing_reviews SELECT publishing_job_id,reviewed_by,2,decision,evidence,note,external_post_id,published_url,created_at FROM publishing_reviews")) {
                    var save=c.setSavepoint();
                    UUID job=fixture(c,"VIDEO");
                    authorize(c,job);
                    exec(c,mutation);
                    assertFalse(authorized(c,job),mutation);
                    c.rollback(save);
                }
            } finally { c.rollback(); }
        }
    }

    private static void schema(Connection c) throws SQLException {
        for(String ddl:List.of(
            "publishing_jobs(id uuid,post_id uuid,social_account_id uuid,status text,attempt_count integer,last_error text,external_post_id text,published_at timestamptz,published_url text,next_retry_at timestamptz,locked_until timestamptz)",
            "publishing_attempts(publishing_job_id uuid,attempt_number integer,status text,error_message text,started_at timestamptz,finished_at timestamptz)",
            "post_media(id uuid,post_id uuid,media_type text,public_url text,display_order integer)",
            "company_sheet_threads_parts(job_id uuid)",
            "group_publishing_tasks(post_id uuid)",
            "campaign_jobs(publishing_job_id uuid)",
            "facebook_bulk_run_jobs(publishing_job_id uuid)",
            "threads_sheet_auto_jobs(job_id uuid)",
            "company_sheet_dispatch_jobs(job_id uuid,source_id uuid,source_row_number integer,media_snapshot text)",
            "company_sheet_sources(id uuid,workspace_id uuid,target_platform text)",
            "company_sheet_draft_rows(source_id uuid,source_row_number integer,post_id uuid,hold_reason text)",
            "posts(id uuid,workspace_id uuid,status text,approval_status text)",
            "social_accounts(id uuid,workspace_id uuid,platform text)",
            "company_sheet_receipt_writeback(job_id uuid,source_id uuid,source_row_number integer)",
            "publishing_reviews(publishing_job_id uuid,reviewed_by uuid,attempt_number integer,decision text,evidence text,note text,external_post_id text,published_url text,created_at timestamptz)",
            "workspace_members(workspace_id uuid,user_id uuid,role text)"))
            exec(c,"CREATE TEMP TABLE "+ddl+" ON COMMIT DROP");
    }

    private static UUID fixture(Connection c,String media) throws SQLException {
        UUID job=UUID.randomUUID(),post=UUID.randomUUID(),account=UUID.randomUUID(),
                source=UUID.randomUUID(),workspace=UUID.randomUUID(),asset=UUID.randomUUID(),reviewer=UUID.randomUUID();
        String url="https://res.cloudinary.com/test/"+("IMAGE".equals(media)?"image":"video")+"/upload/test";
        exec(c,"INSERT INTO posts VALUES (?,?,'READY','APPROVED')",post,workspace);
        exec(c,"INSERT INTO social_accounts VALUES (?,?,'THREADS')",account,workspace);
        exec(c,"INSERT INTO company_sheet_sources VALUES (?,?,'THREADS')",source,workspace);
        exec(c,"INSERT INTO company_sheet_draft_rows VALUES (?,2,?,NULL)",source,post);
        exec(c,"INSERT INTO post_media VALUES (?,?,?,?,1)",asset,post,media,url);
        exec(c,"INSERT INTO company_sheet_dispatch_jobs VALUES (?,?,2,?)",job,source,asset+":"+media+":"+url);
        exec(c,"INSERT INTO publishing_jobs VALUES (?,?,?,'FAILED',3,?,NULL,NULL,NULL,NULL,NULL)",job,post,account,CompanyThreadsRetryPolicy.TERMINAL_ERROR);
        for(int n=1;n<=3;n++)
            exec(c,"INSERT INTO publishing_attempts VALUES (?,?,'FAILED',?,now()-interval '2 minutes',now()-interval '1 minute')",job,n,
                n==3?CompanyThreadsRetryPolicy.TERMINAL_ERROR:CompanyThreadsRetryPolicy.PROOF);
        exec(c,"INSERT INTO workspace_members VALUES (?,?,'ADMIN')",workspace,reviewer);
        return job;
    }
    private static void authorize(Connection c,UUID job)throws SQLException {
        exec(c,"INSERT INTO publishing_reviews SELECT ?,user_id,3,'CONFIRM_NOT_PUBLISHED','verified ledger','verified Threads',NULL,NULL,now() FROM workspace_members",job);
        exec(c,"UPDATE publishing_jobs SET status='PENDING',next_retry_at=now(),last_error=? WHERE id=?",CompanyThreadsRetryPolicy.TERMINAL_PROOF,job);
    }
    private static boolean eligible(Connection c,UUID job)throws SQLException {
        return check(c,job,CompanyThreadsRetryPolicy.TERMINAL_ELIGIBLE,CompanyThreadsRetryPolicy.TERMINAL_ERROR);
    }
    private static boolean authorized(Connection c,UUID job)throws SQLException {
        return check(c,job,CompanyThreadsRetryPolicy.TERMINAL_AUTHORIZED);
    }
    private static boolean check(Connection c,UUID job,String predicate,Object... parameters)throws SQLException {
        try(var statement=c.prepareStatement("SELECT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.id=? AND ("+predicate+"))")){
            statement.setObject(1,job);
            for(int i=0;i<parameters.length;i++) statement.setObject(i+2,parameters[i]);
            try(var result=statement.executeQuery()){assertTrue(result.next());return result.getBoolean(1);}
        }
    }
    private static void exec(Connection c,String sql,Object... parameters)throws SQLException {
        try(var statement=c.prepareStatement(sql)){for(int i=0;i<parameters.length;i++)statement.setObject(i+1,parameters[i]);statement.execute();}
    }
}
