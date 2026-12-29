package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** Separate failure marker: never counts as a successful receipt, never creates/retries a post. */
@Service
final class CompanySheetFailureWriteback {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetWritebackGoogle google;
    private final TransactionTemplate tx;
    private final boolean enabled;
    CompanySheetFailureWriteback(JdbcTemplate db, AccessService access, CompanySheetWritebackGoogle google,
            TransactionTemplate tx, @Value("${app.company-sheet.writeback.enabled:false}") boolean enabled,
            @Value("${app.company-sheet.writeback.worker-enabled:false}") boolean workerEnabled) {
        this.db=db; this.access=access; this.google=google; this.tx=tx; this.enabled=enabled && workerEnabled;
    }
    private record Target(String spreadsheet, int gid, String fingerprint) {}
    private static final String COMMON = """
        JOIN company_sheet_discovery dis ON dis.source_id=s.id AND dis.auto_enabled
        JOIN company_sheet_dispatch_status l ON l.source_id=s.id AND l.live_enabled AND l.actor_user_id=dis.actor_user_id
        WHERE s.workspace_id=? AND s.id=? AND d.source_row_number=? AND j.id=? AND s.desired_enabled
          AND j.status='FAILED' AND j.published_at IS NULL AND nullif(btrim(j.published_url),'') IS NULL
          AND NOT EXISTS(SELECT 1 FROM company_sheet_sources other WHERE other.id<>s.id
              AND other.spreadsheet_id=s.spreadsheet_id AND other.tab_gid=s.tab_gid AND other.desired_enabled)
        """;
    private static final String SOCIAL = """
        SELECT s.spreadsheet_id,s.tab_gid,d.fingerprint FROM company_sheet_sources s
        JOIN company_sheet_draft_rows d ON d.source_id=s.id
        JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
        JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
        JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=p.id
        JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id AND a.platform=s.target_platform
        """ + COMMON + """
          AND s.target_platform IN ('THREADS','FACEBOOK_PAGE') AND j.locked_until IS NULL
          AND nullif(btrim(j.external_post_id),'') IS NULL AND j.attempt_count>0
          AND j.attempt_count=(SELECT count(*) FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)
          AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
              AND (pa.status IS DISTINCT FROM 'FAILED' OR pa.finished_at IS NULL))
          AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id AND other.id<>j.id)
          AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=p.id)
          AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback wb WHERE wb.source_id=s.id AND wb.source_row_number=d.source_row_number)
        """;
    private static final String GROUP = """
        SELECT s.spreadsheet_id,s.tab_gid,d.fingerprint FROM company_sheet_sources s
        JOIN company_sheet_draft_rows d ON d.source_id=s.id
        JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
        JOIN company_sheet_group_tasks m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
        JOIN group_publishing_tasks j ON j.id=m.task_id AND j.post_id=p.id AND j.facebook_group_id=s.facebook_group_id
        JOIN facebook_groups g ON g.id=j.facebook_group_id AND g.workspace_id=s.workspace_id
        JOIN group_dispatch_inbox i ON i.task_id=j.id AND i.state='FAILED' AND i.result_code='PROVIDER_DEFINITIVE_FAILURE'
        JOIN group_dispatch_outbox o ON o.event_id=i.event_id AND o.task_id=j.id AND o.state='DIRECT_RESERVED'
        """ + COMMON + """
          AND s.target_platform='FACEBOOK_GROUP' AND nullif(btrim(i.remote_post_id),'') IS NULL
          AND NOT EXISTS(SELECT 1 FROM group_dispatch_inbox other WHERE other.task_id=j.id AND other.event_id<>i.event_id)
          AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=p.id AND other.id<>j.id)
          AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id)
          AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback wb WHERE wb.source_id=s.id AND wb.source_row_number=d.source_row_number)
        """;
    private List<Target> select(UUID workspace, UUID source, int row, UUID job, boolean group, boolean lock) {
        return db.query((group?GROUP:SOCIAL)+(lock?" FOR UPDATE OF d,j":""),
                (rs,n)->new Target(rs.getString(1),rs.getInt(2),rs.getString(3)),workspace,source,row,job);
    }
    /** Invoked only from the existing authorized company dispatch loop for its current failed head. */
    void mark(UUID workspace, UUID source, int row, UUID job, boolean group) {
        if (!enabled || job==null) return;
        try {
            access.admin(workspace);
            tx.executeWithoutResult(st->{
                var targets=select(workspace,source,row,job,group,true);
                if(targets.size()!=1) return;
                if(Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM company_sheet_failure_writeback
                      WHERE source_id=? AND source_row_number=? AND job_id=?)
                    """,Boolean.class,source,row,job))) return;
                var target=targets.getFirst();
                try {
                    String token=google.token(workspace);
                    var grid=google.read(target.spreadsheet(),target.gid(),row,token);
                    CompanySheetRows.validateHeader(grid.header());
                    var plan=CompanySheetApprovalRules.failurePlan(row,target.fingerprint(),grid.row(),grid.unsafePublishResultFormula());
                    if(plan==CompanySheetApprovalRules.FailurePlan.HOLD) return;
                    access.admin(workspace);
                    if(!select(workspace,source,row,job,group,false).equals(targets)) return;
                    if(plan==CompanySheetApprovalRules.FailurePlan.WRITE) {
                        // Never modify L or M, never overwrite an unapproved or edited row.
                        google.write(workspace,target.spreadsheet(),target.gid(),row,Map.of("G"+row,CompanySheetApprovalRules.FAILURE_LABEL),grid,token);
                        var priorLayout=grid.layout();
                        grid=google.read(target.spreadsheet(),target.gid(),row,token);
                        if(!priorLayout.equals(grid.layout())) return;
                        CompanySheetRows.validateHeader(grid.header());
                        if(CompanySheetApprovalRules.failurePlan(row,target.fingerprint(),grid.row(),grid.unsafePublishResultFormula())
                                !=CompanySheetApprovalRules.FailurePlan.ALREADY_WRITTEN) return;
                    }
                    db.update("""
                        INSERT INTO company_sheet_failure_writeback(source_id,source_row_number,job_id)
                        VALUES(?,?,?) ON CONFLICT DO NOTHING
                        """,source,row,job);
                } catch(InterruptedException ex) { Thread.currentThread().interrupt(); }
                catch(java.io.IOException | RuntimeException ex) {
                    LoggerFactory.getLogger(getClass()).warn("Company failure writeback source {} row {}: {}",source,row,ex.getClass().getSimpleName());
                }
            });
        } catch(RuntimeException ex) {
            LoggerFactory.getLogger(getClass()).warn("Company failure writeback scope {} row {}: {}",source,row,ex.getClass().getSimpleName());
        }
    }
}
