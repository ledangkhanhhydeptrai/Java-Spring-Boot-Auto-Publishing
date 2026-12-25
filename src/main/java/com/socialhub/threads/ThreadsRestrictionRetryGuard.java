package com.socialhub.threads;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public final class ThreadsRestrictionRetryGuard {

    private final JdbcTemplate db;

    public ThreadsRestrictionRetryGuard(JdbcTemplate db) {
        this.db = db;
    }

    public boolean hasSafeAttempt(UUID jobId, UUID accountId) {

        if (jobId == null || accountId == null) {
            return false;
        }

        return Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM publishing_jobs j
                            JOIN publishing_attempts pa
                              ON pa.publishing_job_id=j.id
                             AND pa.attempt_number=j.attempt_count
                            JOIN company_sheet_dispatch_jobs m
                              ON m.job_id=j.id
                            JOIN company_sheet_sources s
                              ON s.id=m.source_id
                            JOIN company_sheet_draft_rows d
                              ON d.source_id=m.source_id
                             AND d.source_row_number=m.source_row_number
                             AND d.post_id=j.post_id
                            JOIN social_accounts a
                              ON a.id=j.social_account_id
                             AND a.workspace_id=s.workspace_id
                            WHERE j.id=?
                              AND j.social_account_id=?
                              AND a.platform='THREADS'
                              AND a.status='CONNECTED'
                              AND a.token_expires_at>now()
                              AND s.target_platform='THREADS'
                              AND d.hold_reason IS NULL
                              AND j.status='FAILED'
                              AND j.attempt_count BETWEEN 1 AND 2
                              AND j.last_error=?
                              AND j.external_post_id IS NULL
                              AND j.published_url IS NULL
                              AND j.published_at IS NULL
                              AND pa.status='FAILED'
                              AND pa.error_message=?
                              AND pa.finished_at IS NOT NULL
                              AND pa.finished_at>=pa.started_at
                              AND NOT EXISTS (
                                  SELECT 1
                                  FROM publishing_attempts x
                                  WHERE x.publishing_job_id=j.id
                                    AND x.status IN (
                                        'SUCCESS',
                                        'UNKNOWN',
                                        'PROCESSING'
                                    )
                              )
                              AND NOT EXISTS (
                                  SELECT 1
                                  FROM publishing_reviews r
                                  WHERE r.publishing_job_id=j.id
                              )
                              AND NOT EXISTS (
                                  SELECT 1
                                  FROM company_sheet_threads_parts tp
                                  WHERE tp.job_id=j.id
                              )
                              AND NOT EXISTS (
                                  SELECT 1
                                  FROM company_sheet_receipt_writeback wb
                                  WHERE wb.job_id=j.id
                                     OR (
                                         wb.source_id=m.source_id
                                         AND wb.source_row_number=
                                             m.source_row_number
                                     )
                              )
                        )
                        """,
                Boolean.class,
                jobId,
                accountId,
                CompanyThreadsRetryPolicy.RESTRICTION_ERROR,
                CompanyThreadsRetryPolicy.RESTRICTION_ERROR
        ));
    }
}