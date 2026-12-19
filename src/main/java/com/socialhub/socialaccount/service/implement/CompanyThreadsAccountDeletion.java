package com.socialhub.socialaccount.service.implement;

import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import com.socialhub.common.ApiException;

/** Only paused, fully mapped Company Sheet Threads history is eligible. */
@Service
@RequiredArgsConstructor
public class CompanyThreadsAccountDeletion {
    private final JdbcTemplate db;

    @Transactional(propagation = Propagation.MANDATORY)
    public void prepare(UUID workspace, UUID account, String externalId) {
        // Account row is already locked by caller. NOWAIT avoids waiting on a claim
        // holding source/job locks in the opposite order.
        db.queryForList("SELECT id FROM company_sheet_sources WHERE workspace_id=? ORDER BY id FOR UPDATE NOWAIT", workspace);
        db.queryForList("SELECT d.source_id FROM company_sheet_discovery d JOIN company_sheet_sources s ON s.id=d.source_id WHERE s.workspace_id=? FOR UPDATE OF d NOWAIT", workspace);
        db.queryForList("SELECT d.source_id FROM company_sheet_dispatch_status d JOIN company_sheet_sources s ON s.id=d.source_id WHERE s.workspace_id=? FOR UPDATE OF d NOWAIT", workspace);
        if (count("""
            SELECT count(*) FROM company_sheet_sources s
            LEFT JOIN company_sheet_discovery d ON d.source_id=s.id
            LEFT JOIN company_sheet_dispatch_status l ON l.source_id=s.id
            WHERE s.workspace_id=? AND s.target_platform='THREADS'
              AND (s.desired_enabled OR coalesce(d.auto_enabled,false)
                   OR coalesce(l.live_enabled,false) OR d.lease_token IS NOT NULL)
            """, workspace) != 0) conflict("Tạm dừng các brand Threads trong workspace trước khi xóa.");
        var jobs = db.queryForList("SELECT id FROM publishing_jobs WHERE social_account_id=? ORDER BY id FOR UPDATE NOWAIT", account);
        if (jobs.isEmpty()) conflict("Lịch đăng đã thay đổi; vui lòng thử lại.");
        db.queryForList("""
            SELECT d.source_id FROM company_sheet_draft_rows d
            JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
            JOIN publishing_jobs j ON j.id=m.job_id
            JOIN posts p ON p.id=j.post_id
            WHERE j.social_account_id=? FOR UPDATE OF d,p,m NOWAIT
            """, account);
        long eligible = count("""
            SELECT count(*) FROM publishing_jobs j
            JOIN company_sheet_dispatch_jobs m ON m.job_id=j.id
            JOIN company_sheet_sources s ON s.id=m.source_id
            JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number AND d.post_id=j.post_id
            JOIN posts p ON p.id=j.post_id
            WHERE j.social_account_id=? AND s.workspace_id=? AND s.target_platform='THREADS'
              AND d.hold_reason IS NULL AND j.locked_until IS NULL AND j.processing_started_at IS NULL
              AND p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED','PUBLISHED')
              AND NOT EXISTS (SELECT 1 FROM publishing_jobs x WHERE x.post_id=j.post_id AND x.id<>j.id)
              AND NOT EXISTS (SELECT 1 FROM group_publishing_tasks x WHERE x.post_id=j.post_id)
              AND NOT EXISTS (SELECT 1 FROM company_sheet_threads_parts x WHERE x.job_id=j.id)
              AND NOT EXISTS (SELECT 1 FROM company_sheet_failure_writeback x WHERE x.job_id=j.id)
              AND NOT EXISTS (SELECT 1 FROM publishing_attempts x WHERE x.publishing_job_id=j.id AND x.status IN ('PROCESSING','UNKNOWN'))
              AND ((j.status='PUBLISHED' AND EXISTS (SELECT 1 FROM company_sheet_receipt_writeback w
                    WHERE w.job_id=j.id AND w.source_id=m.source_id AND w.source_row_number=m.source_row_number
                      AND w.state='WRITTEN' AND w.written_at IS NOT NULL))
                OR (j.status='PENDING' AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM company_sheet_receipt_writeback w WHERE w.job_id=j.id OR (w.source_id=m.source_id AND w.source_row_number=m.source_row_number))
                    AND NOT EXISTS (SELECT 1 FROM publishing_reviews r WHERE r.publishing_job_id=j.id)
                    AND (SELECT count(*) FROM publishing_attempts a WHERE a.publishing_job_id=j.id)=j.attempt_count
                    AND (j.attempt_count=0 OR (j.attempt_count BETWEEN 1 AND 2 AND j.last_error='COMPANY_THREADS_PRE_PUBLISH_SAFE_V84'
                      AND NOT EXISTS (SELECT 1 FROM publishing_attempts a WHERE a.publishing_job_id=j.id AND
                         (a.status<>'FAILED' OR a.error_message IS DISTINCT FROM 'COMPANY_THREADS_PRE_PUBLISH_SAFE_V84' OR a.finished_at IS NULL OR a.finished_at<a.started_at))))))
            """, account, workspace);
        if (eligible != jobs.size()) conflict("Còn lịch đăng hoặc lịch sử chưa đủ điều kiện xóa an toàn.");
        int held = db.update("""
            UPDATE company_sheet_draft_rows d SET hold_reason=CASE WHEN j.status='PUBLISHED' THEN 'ACCOUNT_DELETED_PUBLISHED' ELSE 'ACCOUNT_DELETED_PENDING' END
            FROM company_sheet_dispatch_jobs m JOIN publishing_jobs j ON j.id=m.job_id
            WHERE j.social_account_id=? AND d.source_id=m.source_id AND d.source_row_number=m.source_row_number AND d.hold_reason IS NULL
            """, account);
        if (held != jobs.size()) conflict("Dữ liệu dòng đã thay đổi; vui lòng thử lại.");
        db.update("UPDATE excel_imports SET social_account_id=NULL WHERE social_account_id=?", account);
        db.update("DELETE FROM company_sheet_brand_accounts WHERE workspace_id=? AND external_account_id=?", workspace, externalId);
    }

    private long count(String sql, Object... args) {
        Long value = db.queryForObject(sql, Long.class, args);
        if (value == null) throw new IllegalStateException("Missing count");
        return value;
    }

    private static void conflict(String message) {
        throw new ApiException(HttpStatus.CONFLICT, message);
    }
}
