package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import com.socialhub.threads.CompanyThreadsRetryPolicy;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.UUID;

/** Explicit, single-row authorization. Never publishes, changes account, or resumes a source. */
@Service
public class CompanySheetCancelledRetryService {
    private final JdbcTemplate db;
    private final AccessService access;
    private final TransactionTemplate tx;
    private final CompanySheetDispatchGuard guard;

    public CompanySheetCancelledRetryService(JdbcTemplate db, AccessService access,
            TransactionTemplate tx, CompanySheetDispatchGuard guard) {
        this.db=db; this.access=access; this.tx=tx; this.guard=guard;
    }

    public record Result(UUID sourceId,int row,UUID jobId,String state) {}
    record Candidate(CompanySheetDispatchGuard.Row row,UUID job,UUID account,UUID recovery,String snapshot) {}

    // Reuse the exact V104 terminal proof, then require recovery of the same account
    // for the incident during its only failed attempt.
    static final String SELECT = """
        SELECT s.workspace_id,s.id,d.source_row_number,d.post_id,s.spreadsheet_id,s.tab_gid,d.fingerprint,
               dis.actor_user_id,p.content,s.target_platform,p.topic,d.subject,j.id,a.id,rr.id,m.media_snapshot
        FROM company_sheet_sources s
        JOIN company_sheet_discovery dis ON dis.source_id=s.id
        JOIN company_sheet_dispatch_status live ON live.source_id=s.id
        JOIN company_sheet_draft_rows d ON d.source_id=s.id
        JOIN posts p ON p.id=d.post_id
        JOIN publishing_jobs j ON j.post_id=p.id
        JOIN company_sheet_dispatch_jobs m ON m.job_id=j.id AND m.source_id=d.source_id
            AND m.source_row_number=d.source_row_number
        JOIN social_accounts a ON a.id=j.social_account_id
        JOIN threads_account_health_alerts h ON h.account_id=a.id
        JOIN publishing_attempts pa ON pa.publishing_job_id=j.id AND pa.attempt_number=1
        JOIN threads_restriction_recoveries rr ON rr.account_id=a.id
        JOIN workspace_members wm ON wm.workspace_id=s.workspace_id AND wm.user_id=rr.verified_by
            AND wm.role IN ('OWNER','ADMIN')
        WHERE s.workspace_id=? AND s.id=? AND d.source_row_number=?
          AND NOT s.desired_enabled AND NOT live.live_enabled AND dis.lease_token IS NULL
          AND a.status='CONNECTED' AND a.token_expires_at>clock_timestamp()
          AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
          AND h.state='RECOVERED' AND h.provider_subcode IS NULL
          AND rr.incident_at BETWEEN pa.started_at AND pa.finished_at
          AND rr.verified_at>=pa.finished_at AND rr.verified_at<=clock_timestamp()
          AND rr.verification_method='OPERATOR_VERIFIED' AND nullif(btrim(rr.evidence),'') IS NOT NULL
          AND a.last_connected_at<=rr.verified_at AND h.changed_at>=rr.verified_at
          AND NOT EXISTS (SELECT 1 FROM threads_restriction_recoveries newer
              WHERE newer.account_id=a.id AND newer.verified_at>rr.verified_at)
          AND NOT EXISTS (SELECT 1 FROM company_sheet_sources other WHERE other.id<>s.id
              AND other.spreadsheet_id=s.spreadsheet_id AND other.tab_gid=s.tab_gid AND other.desired_enabled)
          AND NOT EXISTS (SELECT 1 FROM campaign_jobs c WHERE c.publishing_job_id=j.id)
          AND NOT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id)
          AND NOT EXISTS (SELECT 1 FROM threads_sheet_auto_jobs t WHERE t.job_id=j.id)
          AND m.media_snapshot=coalesce((SELECT string_agg(pm.id::text||':'||pm.media_type||':'||pm.public_url,
              chr(10) ORDER BY pm.display_order,pm.id) FROM post_media pm WHERE pm.post_id=p.id),'')
          AND (
        """ + CompanySheetSafeCancellation.PREDICATE + """
          ) FOR UPDATE OF s,dis,live,d,p,j,a,h,pa,rr,m
        """;

    private Candidate candidate(UUID workspace,UUID source,int row) {
        var result=db.query(SELECT,(rs,n)->new Candidate(
                new CompanySheetDispatchGuard.Row(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
                    rs.getInt(3),rs.getObject(4,UUID.class),rs.getString(5),rs.getInt(6),rs.getString(7),
                    rs.getObject(8,UUID.class),rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12)),
                rs.getObject(13,UUID.class),rs.getObject(14,UUID.class),rs.getObject(15,UUID.class),rs.getString(16)),
                workspace,source,row);
        if(result.size()!=1) throw conflict("Không đủ bằng chứng retry an toàn: kiểm tra Sheet đã dừng, job đã hủy và tài khoản cũ đã phục hồi.");
        return result.getFirst();
    }

    public Result retry(UUID workspace,UUID source,int row,boolean confirmed) {
        access.admin(workspace);
        if(!confirmed||row<2) throw new ApiException(HttpStatus.BAD_REQUEST,"Cần confirmRetry=true và dòng hợp lệ");
        if(!guard.enabled()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Company Sheet Threads dispatch chưa bật");
        UUID actor=access.userId();
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đang bảo trì");
            Result result=Objects.requireNonNull(tx.execute(st->{
                // Serialize with source enable/pause before inspecting the job.
                db.execute("SET LOCAL lock_timeout = '5s'");
                var paused=db.query("""
                    SELECT id FROM company_sheet_sources WHERE id=? AND workspace_id=?
                      AND archived_at IS NULL AND target_platform='THREADS' AND NOT desired_enabled FOR UPDATE
                    """,(rs,n)->rs.getObject(1,UUID.class),source,workspace);
                if(paused.size()!=1) throw conflict("Tạm dừng đúng Sheet Threads trước khi retry.");
                Candidate c=candidate(workspace,source,row);
                guard.verifyCancelledRetry(c.row(),c.job(),c.snapshot());
                access.admin(workspace);
                if(!c.equals(candidate(workspace,source,row))) throw conflict("Dữ liệu retry đã thay đổi.");
                int authorized=db.update("""
                    INSERT INTO threads_restriction_retry_authorizations(job_id,attempt_number,recovery_id)
                    VALUES (?,1,?) ON CONFLICT (job_id,attempt_number) DO NOTHING
                    """,c.job(),c.recovery());
                if(authorized!=1) throw conflict("Job đã được cấp quyền retry.");
                int changed=db.update("""
                    UPDATE publishing_jobs SET status='PENDING',last_error=?,next_retry_at=clock_timestamp(),
                        processing_started_at=NULL,locked_until=NULL
                    WHERE id=? AND social_account_id=? AND status='CANCELLED' AND attempt_count=1
                      AND last_error=? AND external_post_id IS NULL AND published_url IS NULL AND published_at IS NULL
                    """,CompanyThreadsRetryPolicy.RESTRICTION_PROOF,c.job(),c.account(),CompanyThreadsRetryPolicy.RESTRICTION_ERROR);
                if(changed!=1) throw conflict("Job đã thay đổi.");
                // Same cleanup as verified restriction recovery; no successful receipt is deleted.
                db.update("DELETE FROM company_sheet_failure_writeback WHERE job_id=?",c.job());
                return new Result(source,row,c.job(),"PENDING");
            }));
            LoggerFactory.getLogger(getClass()).info("Company Sheet cancelled retry authorized workspace={} source={} row={} job={} actor={}",
                workspace,source,row,result.jobId(),actor);
            return result;
        }
    }

    private static ApiException conflict(String message) { return new ApiException(HttpStatus.CONFLICT,message); }
}
