package com.socialhub.googlesheets.company;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An authorized discovery page has seen an already-imported row with G=Đăng
 * and empty L/M. Only its existing, unique PUBLISHED receipt may be queued.
 * No publisher, job mutation, new receipt, or direct Google write.
 */
final class CompanySheetReceiptDrift {
    private CompanySheetReceiptDrift() {}
    private static final int MAX_PAGE_ROWS=200;

    static List<Integer> observedRows(List<CompanySheetDraftService.Finding> findings) {
        // ALREADY_IMPORTED means exact stored content fingerprint at this row.
        // ELIGIBLE requires approved G and empty L/M; IMPORTED_HELD is excluded.
        return findings.stream()
                .filter(f -> f.decision()==CompanySheetDraftRules.Decision.ALREADY_IMPORTED
                        && f.reason()==CompanySheetRows.Reason.ELIGIBLE && f.rowNumber()>=2)
                .map(CompanySheetDraftService.Finding::rowNumber)
                .distinct().sorted().limit(MAX_PAGE_ROWS).toList();
    }

    // Preserve the actual job, attempt count, and publication time. The ledger's
    // check constraint requires written_at=NULL while a receipt needs rechecking.
    // A receipt already reverified after this scan began is not re-enqueued.
    static final String QUEUE_SQL="""
            UPDATE company_sheet_receipt_writeback w
            SET state='RETRY',next_due_at=now(),written_at=NULL,updated_at=now()
            FROM company_sheet_draft_rows d
            JOIN company_sheet_sources s ON s.id=d.source_id
            JOIN company_sheet_discovery dis ON dis.source_id=s.id
            JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
            JOIN company_sheet_dispatch_jobs cj ON cj.source_id=d.source_id AND cj.source_row_number=d.source_row_number
            JOIN publishing_jobs j ON j.id=cj.job_id AND j.post_id=p.id
            JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id AND a.platform='THREADS'
            WHERE w.source_id=d.source_id AND w.source_row_number=d.source_row_number AND w.job_id=j.id
              AND w.state='WRITTEN' AND w.written_at IS NOT NULL AND w.updated_at<=:claimedAt
              AND s.workspace_id=:workspace AND s.id=:source AND s.target_platform='THREADS' AND s.desired_enabled=true
              AND dis.auto_enabled=true AND dis.actor_user_id=:actor AND dis.lease_token=:claim AND dis.lease_until>now()
              AND d.source_row_number IN (:rows) AND d.hold_reason IS NULL
              AND j.status='PUBLISHED' AND j.published_at IS NOT NULL
              AND nullif(btrim(j.external_post_id),'') IS NOT NULL AND nullif(btrim(j.published_url),'') IS NOT NULL
              AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id AND other.id<>j.id)
              AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=p.id)
            """;

    static int enqueue(JdbcTemplate db,UUID workspace,UUID source,UUID actor,UUID claim,OffsetDateTime claimedAt,
                       List<CompanySheetDraftService.Finding> findings) {
        var rows=observedRows(findings);
        if(rows.isEmpty()) return 0;
        return new NamedParameterJdbcTemplate(db).update(QUEUE_SQL,Map.of(
                "workspace",workspace,"source",source,"actor",actor,"claim",claim,"claimedAt",claimedAt,"rows",rows));
    }
}
