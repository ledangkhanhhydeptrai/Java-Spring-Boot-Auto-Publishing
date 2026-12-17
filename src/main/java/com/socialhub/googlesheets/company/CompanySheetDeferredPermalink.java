package com.socialhub.googlesheets.company;

/**
 * Published receipts with a rejected current account connection may await reauthorization
 * while unrelated authorized work proceeds. This is not a writeback or a publishing decision.
 * SQL aliases: s = source, d = draft, j = job, m = exact source/row mapping.
 */
final class CompanySheetDeferredPermalink {
    private CompanySheetDeferredPermalink() {}

    static final String PREDICATE = """
        s.target_platform='THREADS'
        AND j.status='PUBLISHED' AND j.published_at IS NOT NULL
        AND j.external_post_id ~ '^[0-9]+$' AND nullif(btrim(j.published_url),'') IS NULL
        AND j.locked_until IS NULL AND j.next_retry_at IS NULL
        AND m.job_id=j.id AND j.post_id=d.post_id
        AND EXISTS(SELECT 1 FROM posts p WHERE p.id=j.post_id AND p.workspace_id=s.workspace_id)
        AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=d.post_id AND other.id<>j.id)
        AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=d.post_id)
        AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback wb
            WHERE wb.job_id=j.id OR (wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number))
        AND j.attempt_count>0
        AND (SELECT count(*) FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)=j.attempt_count
        AND (SELECT count(DISTINCT pa.attempt_number) FROM publishing_attempts pa
            WHERE pa.publishing_job_id=j.id AND pa.attempt_number BETWEEN 1 AND j.attempt_count)=j.attempt_count
        AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
            AND (pa.status IS DISTINCT FROM 'SUCCESS' OR pa.finished_at IS NULL OR pa.finished_at<pa.started_at))
        AND NOT EXISTS(SELECT 1 FROM company_sheet_threads_parts part WHERE part.job_id=j.id AND part.state IS DISTINCT FROM 'PUBLISHED')
        AND EXISTS(SELECT 1 FROM social_accounts a JOIN threads_account_health_alerts h ON h.account_id=a.id
            WHERE a.id=j.social_account_id AND a.platform='THREADS' AND a.workspace_id=s.workspace_id
              AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')
              AND (a.last_connected_at IS NULL OR h.changed_at>=a.last_connected_at))
        """;
}
