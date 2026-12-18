package com.socialhub.threads;

/** Retry only when the server has durably recorded that no publish was submitted. */
public final class CompanyThreadsRetryPolicy {
    private CompanyThreadsRetryPolicy() {}
    public static final int MAX_ATTEMPTS = 3;
    public static final String PROOF = "COMPANY_THREADS_PRE_PUBLISH_SAFE_V84";

    public static boolean canRetry(boolean company, boolean publishStarted, boolean safeFailure, int attempt) {
        return company && !publishStarted && safeFailure && attempt >= 1 && attempt < MAX_ATTEMPTS;
    }

    /** Only explicitly classified temporary guard conflicts, never changed content or access errors. */
    public static boolean isRetryableGuardConflict(String reason) {
        return "SOURCE_PAUSED_OR_NOT_READY".equals(reason) || "GOOGLE_UNAVAILABLE".equals(reason);
    }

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
    public static final String CLAIM = """
        j.attempt_count BETWEEN 1 AND 2 AND j.external_post_id IS NULL
        AND j.published_at IS NULL AND j.published_url IS NULL
        AND j.next_retry_at IS NOT NULL AND j.next_retry_at<=now()
        AND (
        """ + EVIDENCE + ")";
    public static final String GUARD = """
        ((j.status='PENDING' AND j.attempt_count BETWEEN 1 AND 2 AND j.next_retry_at IS NOT NULL AND j.next_retry_at<=now())
          OR (j.status='PROCESSING' AND j.attempt_count BETWEEN 2 AND 3))
        AND (
        """ + EVIDENCE + ")";
}
