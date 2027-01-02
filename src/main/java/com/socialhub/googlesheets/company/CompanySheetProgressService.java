package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

@Service
public class CompanySheetProgressService {
    private final JdbcTemplate db;
    private final AccessService access;

    public CompanySheetProgressService(JdbcTemplate db, AccessService access) {
        this.db = db;
        this.access = access;
    }

    public record Source(UUID sourceId, String brand, String gid, int priority, boolean desiredEnabled,
                         boolean discoveryEnabled, String discoveryState, int nextScanRow, OffsetDateTime lastScanAt,
                         long importedRows, long drafts, long sheetCompleted, List<Integer> timeReviewRows,
                         long pending, long processing, long published,
                         long failed, long review, String targetPlatform, boolean dispatchIntegrated,
                         boolean writebackIntegrated,
                         CompanySheetApprovalSnapshot.Summary sheetCounts, long cancelled,
                         List<RowIssue> reviewRows, List<Integer> cancelledRows) {
    }

    public record Account(UUID accountId, String displayName, String status, long jobs, long pending,
                          long processing, long published, long failed, long review, String platform, long cancelled) {
    }

    public record RowIssue(int sheetRow, String reason) {}

    public record GroupAccount(String accountId, String displayName, String status, long tasks, long pending,
                               long processing, long published, long failed, long review) {
    }

    public record Report(OffsetDateTime snapshotAt, List<Source> sources, List<Account> accounts,
                         boolean dispatchIntegrated, boolean writebackIntegrated, List<GroupAccount> groupAccounts) {
    }

    private static List<RowIssue> reviewRows(java.sql.Array rows) throws java.sql.SQLException {
        if (rows == null) return List.of();
        try {
            List<RowIssue> result = new ArrayList<>();
            for (Object value : (Object[]) rows.getArray()) {
                String[] parts = value.toString().split(":", 2);
                result.add(new RowIssue(Integer.parseInt(parts[0]), parts[1]));
            }
            return List.copyOf(result);
        } finally {
            rows.free();
        }
    }

    private static List<Integer> cancelledRows(java.sql.Array rows) throws java.sql.SQLException {
        if (rows == null) return List.of();
        try {
            List<Integer> result = new ArrayList<>();
            for (Object value : (Object[]) rows.getArray()) {
                result.add(((Number) value).intValue());
            }
            return List.copyOf(result);
        } finally {
            rows.free();
        }
    }

    private static boolean integrated(String platform) {
        return Set.of("THREADS", "FACEBOOK_PAGE", "FACEBOOK_GROUP").contains(platform);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report(UUID workspace) {
        return report(workspace, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report(UUID workspace, String brand) {
        access.admin(workspace);
        String filter = CompanySheetBrandFilter.normalize(brand);
        OffsetDateTime now = db.queryForObject("SELECT transaction_timestamp()", OffsetDateTime.class);
        var sources = db.query("""
                        WITH row_state AS (
                            SELECT d.source_id,d.source_row_number,
                                CASE WHEN s.target_platform='THREADS' AND wb.job_id IS NULL AND gt.n=0
                                     THEN d.source_row_number::text || ':' || d.post_id::text || ':' || d.fingerprint END AS candidate,
                                CASE
                                WHEN p.id IS NULL THEN 'REVIEW'
                                            WHEN d.hold_reason = 'ACCOUNT_DELETED_PUBLISHED' THEN CASE
                                                WHEN s.target_platform = 'THREADS'
                                                     AND jobs.n = 0
                                                     AND wb.state = 'WRITTEN'
                                                     AND wb.written_at IS NOT NULL
                                                     AND p.approval_status = 'APPROVED'
                                                     AND p.status IN ('READY','SCHEDULED','PUBLISHED')
                                                     AND gt.n = 0
                                                     AND NOT EXISTS (
                                                         SELECT 1 FROM publishing_jobs old
                                                         WHERE old.id = wb.job_id
                                                     )
                                                     AND NOT EXISTS (
                                                         SELECT 1 FROM group_publishing_tasks old
                                                         WHERE old.id = wb.job_id
                                                     )
                                                THEN 'PUBLISHED'
                                                ELSE 'REVIEW'
                                            END
                                            WHEN d.hold_reason IS NOT NULL THEN 'REVIEW'
                                WHEN s.target_platform='FACEBOOK_GROUP' THEN CASE
                                    WHEN gt.n=0 AND jobs.n=0 AND p.status='DRAFT' AND p.approval_status='NOT_SUBMITTED' THEN 'DRAFT'
                                    WHEN gt.n<>1 OR gt.target_n<>1 OR jobs.n<>0 THEN 'REVIEW'
                                    WHEN gt.published_n=1 THEN 'PUBLISHED'
                                    WHEN gt.processing_n=1 THEN 'PROCESSING'
                                    WHEN gt.pending_n=1 THEN 'PENDING'
                                    WHEN gt.failed_n=1 THEN 'FAILED' ELSE 'REVIEW' END
                                -- A verified source-row receipt survives removal of a Threads account/job.
                                -- Historical progress only: never infer a current account or recreate a job.
                                WHEN s.target_platform='THREADS' AND jobs.n=0 AND wb.state='WRITTEN' THEN CASE
                                    WHEN wb.written_at IS NOT NULL AND p.approval_status='APPROVED'
                                         AND p.status IN ('READY','SCHEDULED','PUBLISHED') AND gt.n=0
                                         AND NOT EXISTS(SELECT 1 FROM publishing_jobs old WHERE old.id=wb.job_id)
                                         AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks old WHERE old.id=wb.job_id)
                                    THEN 'PUBLISHED' ELSE 'REVIEW' END
                                WHEN jobs.n=0 AND p.status='DRAFT' AND p.approval_status='NOT_SUBMITTED' THEN 'DRAFT'
                                WHEN jobs.n<>1 OR jobs.target_n<>1 THEN 'REVIEW'
                                WHEN jobs.published_n=1 THEN 'PUBLISHED'
                                WHEN jobs.processing_n=1 THEN 'PROCESSING'
                                WHEN jobs.pending_n=1 THEN 'PENDING'
                                WHEN jobs.failed_n=1 THEN 'FAILED'
                                WHEN jobs.cancelled_n=1 THEN 'CANCELLED'
                                ELSE 'REVIEW' END AS state,
                                CASE
                                    WHEN p.id IS NULL THEN 'POST_MISSING'
                                    WHEN d.hold_reason IS NOT NULL THEN d.hold_reason
                                    WHEN s.target_platform='FACEBOOK_GROUP' THEN CASE
                                        WHEN gt.n<>1 OR gt.target_n<>1 OR jobs.n<>0 THEN 'GROUP_JOB_MISMATCH'
                                        ELSE 'GROUP_' || coalesce(gt.job_status,'UNKNOWN') END
                                    WHEN jobs.n=0 AND wb.state='WRITTEN' THEN 'HISTORICAL_RECEIPT_UNVERIFIED'
                                    WHEN jobs.n<>1 OR jobs.target_n<>1 THEN 'JOB_COUNT_OR_PLATFORM_MISMATCH'
                                    ELSE 'JOB_' || coalesce(jobs.job_status,'UNKNOWN')
                                END AS reason
                            FROM company_sheet_sources s
                            JOIN company_sheet_draft_rows d ON d.source_id=s.id
                            LEFT JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
                            LEFT JOIN company_sheet_receipt_writeback wb ON wb.source_id=d.source_id
                                AND wb.source_row_number=d.source_row_number AND s.target_platform='THREADS'
                            LEFT JOIN LATERAL (
                                SELECT count(*) n,
                                    count(*) FILTER (WHERE a.platform=s.target_platform AND a.workspace_id=s.workspace_id) target_n,
                                    count(*) FILTER (WHERE j.status='PUBLISHED' AND j.published_at IS NOT NULL
                                      AND nullif(btrim(j.external_post_id),'') IS NOT NULL
                                      AND nullif(btrim(j.published_url),'') IS NOT NULL) published_n,
                                    count(*) FILTER (WHERE j.status='PROCESSING') processing_n,
                                    count(*) FILTER (WHERE j.status IN ('PENDING','RETRY')) pending_n,
                                    count(*) FILTER (WHERE j.status='FAILED') failed_n,
                                    min(j.status) job_status,
                                    count(*) FILTER (WHERE (
                        """ + CompanySheetSafeCancellation.PREDICATE + """
                                    )) cancelled_n
                                FROM publishing_jobs j LEFT JOIN social_accounts a ON a.id=j.social_account_id
                                WHERE j.post_id=p.id
                             ) jobs ON true
                            LEFT JOIN LATERAL (
                                SELECT count(*) n,
                                    count(*) FILTER(WHERE t.facebook_group_id=s.facebook_group_id AND m.task_id=t.id) target_n,
                                    count(*) FILTER(WHERE t.status='PUBLISHED' AND t.published_at IS NOT NULL AND nullif(btrim(t.published_url),'') IS NOT NULL AND i.state='PUBLISHED' AND i.result_code='PROVIDER_CONFIRMED') published_n,
                                    count(*) FILTER(WHERE t.status='PROCESSING') processing_n,
                                    count(*) FILTER(WHERE t.status IN ('PENDING','READY')) pending_n,
                                    count(*) FILTER(WHERE t.status='FAILED') failed_n, min(t.status) job_status
                                FROM group_publishing_tasks t
                                LEFT JOIN company_sheet_group_tasks m ON m.task_id=t.id AND m.source_id=s.id AND m.source_row_number=d.source_row_number
                                LEFT JOIN group_dispatch_inbox i ON i.task_id=t.id
                                WHERE t.post_id=p.id
                            ) gt ON true
                            WHERE s.workspace_id=? AND s.archived_at IS NULL AND (CAST(? AS text) IS NULL OR s.brand_name=?)
                        ), totals AS (
                            SELECT source_id,count(*) total,
                                array_agg(source_row_number ORDER BY source_row_number) imported_row_numbers,
                                count(*) FILTER (WHERE state='DRAFT') drafts,
                                string_agg(candidate,',' ORDER BY source_row_number) FILTER (WHERE state='DRAFT') candidates,
                                count(*) FILTER (WHERE state='PENDING') pending,
                                count(*) FILTER (WHERE state='PROCESSING') processing,
                                count(*) FILTER (WHERE state='PUBLISHED') published,
                                count(*) FILTER (WHERE state='FAILED') failed,
                                count(*) FILTER (WHERE state='REVIEW') review,
                                count(*) FILTER (WHERE state='CANCELLED') cancelled,
                                (array_agg(source_row_number::text || ':' || reason ORDER BY source_row_number)
                                    FILTER (WHERE state='REVIEW'))[1:100] review_rows,
                                (array_agg(source_row_number ORDER BY source_row_number)
                                    FILTER (WHERE state='CANCELLED'))[1:100] cancelled_rows
                            FROM row_state GROUP BY source_id
                        )
                        SELECT s.id,s.brand_name,s.tab_gid,s.priority,s.desired_enabled,
                            coalesce(dis.auto_enabled,false),
                            CASE WHEN dis.last_state='AUTH_REQUIRED' THEN 'AUTH_REQUIRED'
                                 WHEN NOT s.desired_enabled THEN 'PAUSED'
                                 WHEN dis.source_id IS NULL THEN 'NOT_AUTHORIZED'
                                 WHEN NOT dis.auto_enabled THEN 'PAUSED'
                                 WHEN dis.lease_until>now() THEN 'SCANNING'
                                 ELSE dis.last_state END,
                            coalesce(dis.next_row,2),dis.last_scan_at,
                            coalesce(t.total,0),coalesce(t.drafts,0),coalesce(t.pending,0),
                            coalesce(t.processing,0),coalesce(t.published,0),coalesce(t.failed,0),coalesce(t.review,0),s.target_platform,t.candidates,t.imported_row_numbers,
                            coalesce(t.cancelled,0),t.review_rows,t.cancelled_rows
                        FROM company_sheet_sources s
                        LEFT JOIN totals t ON t.source_id=s.id
                        LEFT JOIN company_sheet_discovery dis ON dis.source_id=s.id
                        WHERE s.workspace_id=? AND s.archived_at IS NULL AND (CAST(? AS text) IS NULL OR s.brand_name=?) ORDER BY s.priority,s.created_at,s.id
                        """, (rs, n) -> {
                    var observed = SheetCompletionView.summarize(workspace, rs.getObject(1, UUID.class), rs.getString(18));
                    var rowNumbers = rs.getArray(19);
                    CompanySheetApprovalSnapshot.Summary sheetCounts;
                    try {
                        sheetCounts = CompanySheetApprovalSnapshot.summarize(workspace, rs.getObject(1, UUID.class),
                                rowNumbers == null ? new Object[0] : (Object[]) rowNumbers.getArray());
                    } finally {
                        if (rowNumbers != null) rowNumbers.free();
                    }
                    return new Source(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4),
                            rs.getBoolean(5), rs.getBoolean(6), rs.getString(7), rs.getInt(8), rs.getObject(9, OffsetDateTime.class),
                            rs.getLong(10), rs.getLong(11) - observed.completed(), observed.completed(), observed.timeReviewRows(), rs.getLong(12), rs.getLong(13), rs.getLong(14), rs.getLong(15), rs.getLong(16), rs.getString(17), integrated(rs.getString(17)), integrated(rs.getString(17)), sheetCounts, rs.getLong(20),
                            reviewRows(rs.getArray(21)), cancelledRows(rs.getArray(22)));
                },
                workspace, filter, filter, workspace, filter, filter);
        var accounts = db.query("""
                WITH jobs AS (
                    SELECT j.social_account_id,
                        CASE WHEN j.status='PUBLISHED' AND j.published_at IS NOT NULL
                           AND nullif(btrim(j.external_post_id),'') IS NOT NULL
                           AND nullif(btrim(j.published_url),'') IS NOT NULL THEN 'PUBLISHED'
                        WHEN j.status IN ('PENDING','RETRY') THEN 'PENDING'
                        WHEN j.status='PROCESSING' THEN 'PROCESSING'
                        WHEN j.status='FAILED' THEN 'FAILED'
                        WHEN (
                """ + CompanySheetSafeCancellation.PREDICATE + """
                        ) THEN 'CANCELLED' ELSE 'REVIEW' END AS state
                    FROM company_sheet_sources s
                    JOIN company_sheet_draft_rows d ON d.source_id=s.id
                    JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
                    JOIN publishing_jobs j ON j.post_id=p.id
                    JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id AND a.platform=s.target_platform
                    WHERE s.workspace_id=? AND s.archived_at IS NULL AND (CAST(? AS text) IS NULL OR s.brand_name=?)
                )
                SELECT a.id,a.display_name,a.status,count(j.social_account_id),
                     count(*) FILTER (WHERE j.state='PENDING'),count(*) FILTER (WHERE j.state='PROCESSING'),
                     count(*) FILTER (WHERE j.state='PUBLISHED'),count(*) FILTER (WHERE j.state='FAILED'),
                     count(*) FILTER (WHERE j.state='REVIEW'),a.platform,
                     count(*) FILTER (WHERE j.state='CANCELLED')
                FROM social_accounts a LEFT JOIN jobs j ON j.social_account_id=a.id
                WHERE a.workspace_id=? AND a.platform IN ('THREADS','FACEBOOK_PAGE')
                GROUP BY a.id,a.display_name,a.status,a.platform
                HAVING CAST(? AS text) IS NULL OR count(j.social_account_id)>0
                ORDER BY a.display_name,a.id
                """, (rs, n) -> new Account(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9), rs.getString(10), rs.getLong(11)), workspace, filter, filter, workspace, filter);
        var groupAccounts = db.query("""
                WITH scoped AS (
                    SELECT b.account_id,CASE
                        WHEN t.status='PUBLISHED' AND t.published_at IS NOT NULL AND nullif(btrim(t.published_url),'') IS NOT NULL AND i.state='PUBLISHED' AND i.result_code='PROVIDER_CONFIRMED' THEN 'PUBLISHED'
                        WHEN t.status IN ('PENDING','READY') THEN 'PENDING' WHEN t.status='PROCESSING' THEN 'PROCESSING'
                        WHEN t.status='FAILED' THEN 'FAILED' ELSE 'REVIEW' END state
                    FROM company_sheet_group_tasks m JOIN company_sheet_sources s ON s.id=m.source_id
                    JOIN company_sheet_draft_rows d ON d.source_id=s.id AND d.source_row_number=m.source_row_number
                    JOIN group_publishing_tasks t ON t.id=m.task_id AND t.post_id=d.post_id AND t.facebook_group_id=s.facebook_group_id
                    JOIN group_unipile_task_accounts b ON b.task_id=t.id AND b.workspace_id=s.workspace_id
                    LEFT JOIN group_dispatch_inbox i ON i.task_id=t.id WHERE s.workspace_id=? AND s.archived_at IS NULL AND (CAST(? AS text) IS NULL OR s.brand_name=?)
                ) SELECT a.account_id,a.display_name,CASE WHEN a.paused THEN 'PAUSED' ELSE a.provider_status END,
                    count(j.account_id),count(*) FILTER(WHERE j.state='PENDING'),count(*) FILTER(WHERE j.state='PROCESSING'),
                    count(*) FILTER(WHERE j.state='PUBLISHED'),count(*) FILTER(WHERE j.state='FAILED'),count(*) FILTER(WHERE j.state='REVIEW')
                    FROM group_unipile_accounts a LEFT JOIN scoped j ON j.account_id=a.account_id
                    WHERE a.workspace_id=? GROUP BY a.account_id,a.display_name,a.paused,a.provider_status
                    HAVING CAST(? AS text) IS NULL OR count(j.account_id)>0
                    ORDER BY a.display_name,a.account_id
                """, (rs, n) -> new GroupAccount(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9)), workspace, filter, filter, workspace, filter);
        return new Report(now, List.copyOf(sources), List.copyOf(accounts),
                sources.stream().allMatch(Source::dispatchIntegrated), sources.stream().allMatch(Source::writebackIntegrated), List.copyOf(groupAccounts));
    }
}
