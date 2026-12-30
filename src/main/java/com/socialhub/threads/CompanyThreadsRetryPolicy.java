package com.socialhub.threads;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Retry only when the server has durably recorded that no publish was submitted.
 */
public final class CompanyThreadsRetryPolicy {
    private CompanyThreadsRetryPolicy() {
    }

    public static final int MAX_ATTEMPTS = 3;
    public static final String PROOF = "COMPANY_THREADS_PRE_PUBLISH_SAFE_V84";
    public static final String RESTRICTION_ERROR =
            "Threads activity restricted (2207051); this attempt ended before publish request; keep account held.";

    public static final String RESTRICTION_PROOF =
            "COMPANY_THREADS_RESTRICTION_RECOVERY_V98";

    public static boolean canRetry(boolean company, boolean publishStarted, boolean safeFailure, int attempt) {
        return company && !publishStarted && safeFailure && attempt >= 1 && attempt < MAX_ATTEMPTS;
    }

    public static boolean canRecoverRestriction(
            boolean company,
            boolean publishStarted,
            boolean restrictedBeforePublish,
            boolean recoveryVerified,
            int attempt
    ) {
        return company
                && !publishStarted
                && restrictedBeforePublish
                && recoveryVerified
                && attempt >= 1
                && attempt < MAX_ATTEMPTS;
    }

    /**
     * Only explicitly classified temporary guard conflicts, never changed content or access errors.
     */
    public static boolean isRetryableGuardConflict(String reason) {
        return "SOURCE_PAUSED_OR_NOT_READY".equals(reason) || "GOOGLE_UNAVAILABLE".equals(reason)
                || "GOOGLE_READ_DEFERRED".equals(reason);
    }

    public static boolean isTransientGuard(ApiException error) {
        return error != null && error.status == HttpStatus.CONFLICT
                && isRetryableGuardConflict(error.getMessage());
    }

    // Scheduler defers the same ordered head without a claim or attempt mutation.
    public static int guardDeferSeconds(String reason) {
        return "SOURCE_PAUSED_OR_NOT_READY".equals(reason) ? 60 : 120;
    }

    // At most one extra full guard read per durable publishing attempt, shared
    // across both pre-container and pre-publish phases. Never retry a Meta POST.
    // A read-budget refusal must wait for the scheduler, not poll Google again.
    static final class GuardRecheck {
        private boolean used;

        <T> T verify(Supplier<T> check, BooleanSupplier enoughLease, Pause pause)
                throws InterruptedException {
            try {
                return check.get();
            } catch (ApiException failure) {
                if (used || !isTransientGuard(failure)
                        || "GOOGLE_READ_DEFERRED".equals(failure.getMessage())
                        || Thread.currentThread().isInterrupted() || !enoughLease.getAsBoolean())
                    throw failure;
                used = true;
                pause.waitBeforeRecheck();
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (!enoughLease.getAsBoolean()) throw failure;
                return check.get(); // Full guard, not a cached approval or relaxed check.
            }
        }
    }

    @FunctionalInterface
    interface Pause { void waitBeforeRecheck() throws InterruptedException; }

    // The enclosing queries already scope j to the company source/account. No human review is fabricated.
    // At claim: look up the last completed attempt. At verification: look up the previous attempt.
    public static final String EVIDENCE = """
            j.last_error='COMPANY_THREADS_PRE_PUBLISH_SAFE_V84'
            AND NOT EXISTS (SELECT 1 FROM publishing_attempts done WHERE done.publishing_job_id=j.id AND done.status='SUCCESS')
            AND EXISTS (SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
              AND pa.attempt_number=CASE WHEN j.status='PROCESSING' THEN j.attempt_count-1 ELSE j.attempt_count END
              AND pa.status='FAILED' AND pa.error_message='COMPANY_THREADS_PRE_PUBLISH_SAFE_V84'
              AND pa.finished_at IS NOT NULL AND pa.finished_at>=pa.started_at)
            """;
    // Legacy UNKNOWN stays UNKNOWN. Only an explicitly reviewed, root-verified log
    // proof can unlock one attempt; no general video manual retry is introduced.
    public static final String OPERATOR_PROOF = "COMPANY_THREADS_OPERATOR_PRE_PUBLISH_V85_1";
    public static final String OPERATOR_EVIDENCE = """
            j.last_error='COMPANY_THREADS_OPERATOR_PRE_PUBLISH_V85_1'
            AND ((j.status='PENDING' AND j.attempt_count=1)
              OR (j.status='PROCESSING' AND j.attempt_count=2))
            AND NOT EXISTS (SELECT 1 FROM publishing_attempts done WHERE done.publishing_job_id=j.id AND done.status='SUCCESS')
            AND NOT EXISTS (SELECT 1 FROM company_sheet_threads_parts tp WHERE tp.job_id=j.id)
            AND NOT EXISTS (SELECT 1 FROM company_sheet_receipt_writeback wb WHERE wb.job_id=j.id)
            AND EXISTS (SELECT 1 FROM post_media vm WHERE vm.post_id=j.post_id AND vm.media_type IN ('VIDEO','REEL'))
            AND EXISTS (SELECT 1 FROM publishing_reviews r
              JOIN publishing_attempts pa ON pa.publishing_job_id=r.publishing_job_id AND pa.attempt_number=r.attempt_number
              JOIN company_sheet_dispatch_jobs m ON m.job_id=r.publishing_job_id
              JOIN company_sheet_sources s ON s.id=m.source_id AND s.target_platform='THREADS'
              JOIN workspace_members wm ON wm.workspace_id=s.workspace_id AND wm.user_id=r.reviewed_by AND wm.role IN ('OWNER','ADMIN')
              WHERE r.publishing_job_id=j.id AND r.attempt_number=1
              AND r.decision='CONFIRM_NOT_PUBLISHED' AND nullif(btrim(r.evidence),'') IS NOT NULL
              AND nullif(btrim(r.note),'') IS NOT NULL AND r.external_post_id IS NULL AND r.published_url IS NULL
              AND pa.status='UNKNOWN' AND pa.error_message='Threads result uncertain. Review Backend logs and Threads before any retry.'
              AND pa.finished_at IS NOT NULL AND pa.finished_at>=pa.started_at AND r.created_at>=pa.finished_at)
            """;
    public static final String RESTRICTION_HISTORY = """
            j.external_post_id IS NULL
            AND j.published_at IS NULL
            AND j.published_url IS NULL
            AND j.attempt_count BETWEEN 1 AND 2
            AND j.last_error =
                'Threads activity restricted (2207051); this attempt ended before publish request; keep account held.'
            AND NOT EXISTS (
                SELECT 1 FROM publishing_attempts pa
                WHERE pa.publishing_job_id=j.id
                  AND pa.status IN ('SUCCESS','UNKNOWN','PROCESSING')
            )
            AND EXISTS (
                SELECT 1 FROM publishing_attempts pa
                WHERE pa.publishing_job_id=j.id
                  AND pa.attempt_number=j.attempt_count
                  AND pa.status='FAILED'
                  AND pa.error_message=
                      'Threads activity restricted (2207051); this attempt ended before publish request; keep account held.'
                  AND pa.finished_at IS NOT NULL
                  AND pa.finished_at>=pa.started_at
            )
            AND NOT EXISTS (
                SELECT 1 FROM company_sheet_threads_parts tp
                WHERE tp.job_id=j.id
            )
            AND NOT EXISTS (
                SELECT 1 FROM company_sheet_receipt_writeback wb
                WHERE wb.job_id=j.id
            )
            """;
    // A separate, one-time authorization for an exhausted, proven pre-publish single-media job.
    public static final String TERMINAL_ERROR = "Company Threads pre-publish attempts exhausted; no publish request submitted.";
    public static final String TERMINAL_PROOF = "COMPANY_THREADS_TERMINAL_RECOVERY_V89";
    public static final String TERMINAL_HISTORY = """
            (SELECT count(*) FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id AND pa.attempt_number<=3)=3
            AND (SELECT count(DISTINCT pa.attempt_number) FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
              AND pa.attempt_number BETWEEN 1 AND 3 AND pa.status='FAILED' AND pa.finished_at>=pa.started_at
              AND ((pa.attempt_number IN (1,2) AND pa.error_message='COMPANY_THREADS_PRE_PUBLISH_SAFE_V84')
                OR (pa.attempt_number=3 AND pa.error_message='Company Threads pre-publish attempts exhausted; no publish request submitted.')))=3
            AND NOT EXISTS (SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id
              AND (pa.attempt_number IS NULL OR pa.attempt_number NOT BETWEEN 1 AND 4 OR pa.status IS NULL
                OR pa.status IN ('SUCCESS','UNKNOWN')
                OR (pa.attempt_number=4 AND (j.status<>'PROCESSING' OR pa.status<>'PROCESSING' OR pa.finished_at IS NOT NULL))))
            AND (SELECT count(*) FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)
                = CASE WHEN j.status='PROCESSING' THEN 4 ELSE 3 END
            AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
            AND (SELECT count(*) FROM post_media pm WHERE pm.post_id=j.post_id)=1
            AND EXISTS (SELECT 1 FROM post_media pm WHERE pm.post_id=j.post_id
                AND pm.media_type IN ('IMAGE','VIDEO','REEL')
                AND nullif(btrim(pm.public_url),'') IS NOT NULL
                AND ((pm.media_type='IMAGE' AND pm.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$')
                  OR (pm.media_type IN ('VIDEO','REEL') AND pm.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$')))
            AND NOT EXISTS (SELECT 1 FROM company_sheet_threads_parts tp WHERE tp.job_id=j.id)
            AND NOT EXISTS (SELECT 1 FROM publishing_jobs other WHERE other.post_id=j.post_id AND other.id<>j.id)
            AND NOT EXISTS (SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=j.post_id)
            AND NOT EXISTS (SELECT 1 FROM campaign_jobs c WHERE c.publishing_job_id=j.id)
            AND NOT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id)
            AND NOT EXISTS (SELECT 1 FROM threads_sheet_auto_jobs t WHERE t.job_id=j.id)
            AND EXISTS (SELECT 1 FROM company_sheet_dispatch_jobs m
              JOIN company_sheet_sources s ON s.id=m.source_id AND s.target_platform='THREADS'
              JOIN company_sheet_draft_rows d ON d.source_id=s.id AND d.source_row_number=m.source_row_number AND d.post_id=j.post_id
              JOIN posts p ON p.id=j.post_id AND p.workspace_id=s.workspace_id
              JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id AND a.platform='THREADS'
              WHERE m.job_id=j.id AND d.hold_reason IS NULL
              AND p.status IN ('READY','SCHEDULED') AND p.approval_status='APPROVED'
              AND m.media_snapshot=coalesce((SELECT string_agg(pm.id::text||':'||pm.media_type||':'||pm.public_url,chr(10)
                    ORDER BY pm.display_order,pm.id) FROM post_media pm WHERE pm.post_id=j.post_id),'')
              AND NOT EXISTS (SELECT 1 FROM company_sheet_receipt_writeback wb WHERE wb.job_id=j.id OR (wb.source_id=s.id AND wb.source_row_number=m.source_row_number)))
            """;
    public static final String TERMINAL_ELIGIBLE = """
            j.status='FAILED' AND j.attempt_count=3
            AND j.locked_until IS NULL AND j.next_retry_at IS NULL
            AND j.last_error=?
            AND NOT EXISTS(SELECT 1 FROM publishing_reviews r WHERE r.publishing_job_id=j.id)
            AND
            """ + TERMINAL_HISTORY;
    public static final String TERMINAL_AUTHORIZED = """
            j.last_error='COMPANY_THREADS_TERMINAL_RECOVERY_V89'
            AND ((j.status='PENDING' AND j.attempt_count=3 AND j.next_retry_at<=now() AND j.locked_until IS NULL)
              OR (j.status='PROCESSING' AND j.attempt_count=4 AND j.next_retry_at IS NULL AND j.locked_until>now()))
            AND (SELECT count(*) FROM publishing_reviews r WHERE r.publishing_job_id=j.id)=1
            AND EXISTS (SELECT 1 FROM publishing_reviews r
              JOIN publishing_attempts pa ON pa.publishing_job_id=r.publishing_job_id AND pa.attempt_number=r.attempt_number
              JOIN company_sheet_dispatch_jobs m ON m.job_id=r.publishing_job_id
              JOIN company_sheet_sources s ON s.id=m.source_id
              JOIN workspace_members wm ON wm.workspace_id=s.workspace_id AND wm.user_id=r.reviewed_by AND wm.role IN ('OWNER','ADMIN')
              WHERE r.publishing_job_id=j.id AND r.attempt_number=3 AND r.decision='CONFIRM_NOT_PUBLISHED'
                AND nullif(btrim(r.evidence),'') IS NOT NULL AND nullif(btrim(r.note),'') IS NOT NULL
                AND r.external_post_id IS NULL AND r.published_url IS NULL AND r.created_at>=pa.finished_at)
            AND
            """ + TERMINAL_HISTORY;
    public static final String RESTRICTION_AUTHORIZED = """
            j.last_error='COMPANY_THREADS_RESTRICTION_RECOVERY_V98'
            AND (
                (j.status='PENDING'
                    AND j.attempt_count BETWEEN 1 AND 2
                    AND j.next_retry_at<=now())
                OR
                (j.status='PROCESSING'
                    AND j.attempt_count BETWEEN 2 AND 3)
            )
            AND j.external_post_id IS NULL
            AND j.published_at IS NULL
            AND j.published_url IS NULL
            AND NOT EXISTS (
                SELECT 1 FROM publishing_attempts x
                WHERE x.publishing_job_id=j.id
                  AND x.status IN ('SUCCESS','UNKNOWN')
            )
            AND NOT EXISTS (
                SELECT 1 FROM company_sheet_threads_parts tp
                WHERE tp.job_id=j.id
            )
            AND NOT EXISTS (
                SELECT 1 FROM company_sheet_receipt_writeback wb
                WHERE wb.job_id=j.id
            )
            AND NOT EXISTS (
                SELECT 1 FROM threads_account_health_alerts h
                WHERE h.account_id=j.social_account_id
                  AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')
            )
            AND EXISTS (
                SELECT 1
                FROM threads_restriction_retry_authorizations ra
                JOIN threads_restriction_recoveries rr
                  ON rr.id=ra.recovery_id
                 AND rr.account_id=j.social_account_id
                JOIN publishing_attempts pa
                  ON pa.publishing_job_id=ra.job_id
                 AND pa.attempt_number=ra.attempt_number
                JOIN company_sheet_dispatch_jobs m
                  ON m.job_id=j.id
                JOIN company_sheet_sources s
                  ON s.id=m.source_id
                 AND s.target_platform='THREADS'
                JOIN company_sheet_draft_rows d
                  ON d.source_id=m.source_id
                 AND d.source_row_number=m.source_row_number
                 AND d.post_id=j.post_id
                JOIN social_accounts a
                  ON a.id=j.social_account_id
                 AND a.workspace_id=s.workspace_id
                 AND a.platform='THREADS'
                 AND a.status='CONNECTED'
                 AND a.token_expires_at>now()
                JOIN workspace_members wm
                  ON wm.workspace_id=s.workspace_id
                 AND wm.user_id=rr.verified_by
                 AND wm.role IN ('OWNER','ADMIN')
                WHERE ra.job_id=j.id
                  AND ra.attempt_number=CASE
                      WHEN j.status='PROCESSING'
                      THEN j.attempt_count-1
                      ELSE j.attempt_count
                  END
                  AND pa.status='FAILED'
                  AND pa.error_message=
                      'Threads activity restricted (2207051); this attempt ended before publish request; keep account held.'
                  AND pa.finished_at IS NOT NULL
                  AND pa.finished_at>=pa.started_at
                  AND pa.started_at<=rr.incident_at
                  AND rr.verified_at>=pa.finished_at
                  AND ra.authorized_at>=rr.verified_at
                  AND d.hold_reason IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM company_sheet_receipt_writeback wb
                      WHERE wb.source_id=m.source_id
                        AND wb.source_row_number=m.source_row_number
                  )
            )
            """;

    public static final String CLAIM =
            "(" + RESTRICTION_AUTHORIZED + ") OR ("
                    + TERMINAL_AUTHORIZED + ") OR (" + """
                    j.attempt_count BETWEEN 1 AND 2
                    AND j.external_post_id IS NULL
                    AND j.published_at IS NULL
                    AND j.published_url IS NULL
                    AND j.next_retry_at IS NOT NULL
                    AND j.next_retry_at<=now()
                    AND (
                    """ + "(" + EVIDENCE + ") OR ("
                    + OPERATOR_EVIDENCE + ")))";

    public static final String GUARD =
            "(" + RESTRICTION_AUTHORIZED + ") OR ("
                    + TERMINAL_AUTHORIZED + ") OR (" + """
                    (
                        (j.status='PENDING'
                            AND j.attempt_count BETWEEN 1 AND 2
                            AND j.next_retry_at IS NOT NULL
                            AND j.next_retry_at<=now())
                        OR
                        (j.status='PROCESSING'
                            AND j.attempt_count BETWEEN 2 AND 3)
                    )
                    AND (
                    """ + "(" + EVIDENCE + ") OR ("
                    + OPERATOR_EVIDENCE + ")))";
}
