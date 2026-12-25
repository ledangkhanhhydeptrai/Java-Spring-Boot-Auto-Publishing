package com.socialhub.googlesheets.company;

import com.socialhub.threads.CompanyThreadsRetryPolicy;

/**
 * Historical proof only: a cancelled single-attempt Threads job that never reached
 * publish. Never authorizes a retry, updates an account, or marks a row published.
 * SQL aliases: s = source, d = draft, j = job.
 */
final class CompanySheetSafeCancellation {
    private CompanySheetSafeCancellation() {}

    static final String PREDICATE = """
        s.target_platform='THREADS' AND d.hold_reason IS NULL
        AND j.post_id=d.post_id AND j.status='CANCELLED' AND j.attempt_count=1
        AND j.last_error='%s'
        AND j.scheduled_at IS NOT NULL
        AND j.locked_until IS NULL AND j.next_retry_at IS NULL
        AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
        AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m
            WHERE m.job_id=j.id AND m.source_id=d.source_id AND m.source_row_number=d.source_row_number)
        AND EXISTS(SELECT 1 FROM posts p
            WHERE p.id=d.post_id AND p.workspace_id=s.workspace_id
              AND p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED'))
        AND EXISTS(SELECT 1 FROM social_accounts a
            WHERE a.id=j.social_account_id AND a.platform='THREADS' AND a.workspace_id=s.workspace_id)
        AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=d.post_id AND other.id<>j.id)
        AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=d.post_id)
        AND (SELECT count(*) FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)=1
        AND EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
            AND pa.attempt_number=1 AND pa.status='FAILED' AND pa.error_message=j.last_error
            AND pa.finished_at IS NOT NULL AND pa.finished_at>=pa.started_at
            AND (j.processing_started_at IS NULL OR j.processing_started_at<=pa.finished_at))
        AND NOT EXISTS(SELECT 1 FROM publishing_reviews r WHERE r.publishing_job_id=j.id)
        AND NOT EXISTS(SELECT 1 FROM company_sheet_threads_parts lp WHERE lp.job_id=j.id)
        AND NOT EXISTS(SELECT 1 FROM threads_restriction_retry_authorizations ra WHERE ra.job_id=j.id)
        AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback wb WHERE wb.job_id=j.id
            OR (wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number))
        """.formatted(CompanyThreadsRetryPolicy.RESTRICTION_ERROR);

    // Correlated source-row form for scheduler eligibility and status snapshots.
    static final String ROW_PREDICATE = """
        EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=d.post_id AND (
        """ + PREDICATE + "))";
}
