package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.DriverManager;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** Requires a disposable local database with all Flyway migrations through V102.
 * No external Google or publishing call. All fixtures roll back. */
class CompanySheetRepublishPostgresTest {
    @Test void createsNewPausedCycleWithoutRewritingOldJobs() throws Exception {
        String url=System.getenv("REPUBLISH_TEST_DB_URL");
        assumeTrue(url!=null && url.matches("^jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/socialhub_republish_test$"),
                "Use disposable local socialhub_republish_test only");
        try(var connection=DriverManager.getConnection(url,System.getenv("REPUBLISH_TEST_DB_USERNAME"),System.getenv("REPUBLISH_TEST_DB_PASSWORD"))){
            var ds=new SingleConnectionDataSource(connection,true);
            var db=new JdbcTemplate(ds);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            tx.executeWithoutResult(st->{
                try {
                    UUID workspace=UUID.randomUUID(), actor=UUID.randomUUID(), old=UUID.randomUUID(), other=UUID.randomUUID();
                    UUID post=UUID.randomUUID(), draft=UUID.randomUUID(), account=UUID.randomUUID(), job=UUID.randomUUID();
                    var sheet=UUID.randomUUID().toString().replace("-","");
                    db.update("INSERT INTO users(id,email,password_hash,display_name) VALUES (?,?,?,?)",actor,actor+"@example.invalid","fixture-only","Fixture");
                    db.update("INSERT INTO workspaces(id,name) VALUES (?,?)",workspace,"Fixture");
                    db.update("INSERT INTO workspace_members(workspace_id,user_id,role) VALUES (?,?,'ADMIN')",workspace,actor);
                    db.update("INSERT INTO company_sheet_sources(id,workspace_id,brand_name,spreadsheet_id,tab_gid,tab_name) VALUES (?,?,'Fixture',?,0,'Sheet1'),(?,?,'Other',?,1,'Sheet2')",
                        old,workspace,sheet,other,workspace,sheet);
                    db.update("INSERT INTO company_sheet_discovery(source_id,actor_user_id,auto_enabled) VALUES (?,?,true)",old,actor);
                    db.update("INSERT INTO company_sheet_dispatch_status(source_id,actor_user_id,state) VALUES (?,?,'PAUSED')",old,actor);
                    db.update("INSERT INTO social_accounts(id,workspace_id,platform,external_account_id,display_name) VALUES (?,?,'THREADS','fixture','Test')",account,workspace);
                    db.update("INSERT INTO posts(id,workspace_id,content) VALUES (?,?,'Old content'),(?,?,'Old draft')",post,workspace,draft,workspace);
                    db.update("INSERT INTO company_sheet_draft_rows(source_id,source_row_number,post_id,fingerprint) VALUES (?,2,?,repeat('a',64)),(?,3,?,repeat('b',64))",old,post,old,draft);
                    db.update("INSERT INTO publishing_jobs(id,post_id,social_account_id,status,attempt_count,published_at,external_post_id,published_url) VALUES (?,?,?,'PUBLISHED',1,now(),'123','https://www.threads.com/@fixture/post/abc')",job,post,account);
                    db.update("INSERT INTO company_sheet_dispatch_jobs(job_id,source_id,source_row_number,media_snapshot) VALUES (?,?,2,'fixture')",job,old);
                    db.update("INSERT INTO company_sheet_receipt_writeback(source_id,source_row_number,job_id,state,attempts,next_due_at,written_at) VALUES (?,2,?,'WRITTEN',1,now(),now())",old,job);
                    var access=mock(AccessService.class);when(access.userId()).thenReturn(actor);
                    var audit=mock(CompanySheetAuditService.class);
                    var sources=new CompanySheetSourceService(db,audit);
                    var src=sources.get(workspace,old);
                    var approvals=List.of(List.of("Duyệt Đăng"),List.of("Đăng"),List.of("Đăng"));
                    var rows=List.of(List.of("Duyệt Đăng","","","","","Link bài viết","Thời gian đăng"),
                        List.of("Đăng","","","","","",""),List.of("Đăng","","","","","",""));
                    when(audit.approvalRows(workspace,src.spreadsheetUrl(),"0","Sheet1")).thenReturn(approvals);
                    when(audit.orderPrefix(workspace,src.spreadsheetUrl(),"0","Sheet1",4)).thenReturn(rows);
                    var service=new CompanySheetRepublishService(db,access,sources,audit,tx);
                    var preview=service.preview(workspace,old);
                    assertEquals("READY",preview.state());assertEquals(2,preview.approvedRows());
                    var result=service.confirm(workspace,old,new CompanySheetRepublishService.Request(preview.ticket(),true));
                    assertEquals("PAUSED",result.state());assertNotEquals(old,result.sourceId());
                    assertEquals(2,result.cycle());assertEquals(2,sources.list(workspace).size());
                    assertEquals(0,db.queryForObject("SELECT count(*)::int FROM company_sheet_draft_rows WHERE source_id=?",Integer.class,result.sourceId()));
                    assertEquals("PUBLISHED",db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,job));
                    assertEquals("WRITTEN",db.queryForObject("SELECT state FROM company_sheet_receipt_writeback WHERE source_id=? AND job_id=?",String.class,old,job));
                    assertEquals("Old content",db.queryForObject("SELECT content FROM posts WHERE id=?",String.class,post));
                    assertEquals(false,sources.get(workspace,other).desiredEnabled());
                    assertThrows(ApiException.class,()->service.confirm(workspace,old,new CompanySheetRepublishService.Request(preview.ticket(),true)));
                    Object sp=st.createSavepoint();
                    assertThrows(org.springframework.dao.DataAccessException.class,()->db.update("UPDATE publishing_jobs SET status='PENDING' WHERE id=?",job));
                    st.rollbackToSavepoint(sp);st.releaseSavepoint(sp);
                    sp=st.createSavepoint();
                    assertThrows(org.springframework.dao.DataAccessException.class,()->db.update("UPDATE company_sheet_discovery SET auto_enabled=true WHERE source_id=?",old));
                    st.rollbackToSavepoint(sp);st.releaseSavepoint(sp);
                } finally {st.setRollbackOnly();}
            });
        }
    }
}
