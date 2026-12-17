package com.socialhub.googlesheets.company;

/** Holds only work bound to an unavailable Threads identity; never mutates a job or changes its owner.
 * SQL aliases: a = account; s = source, d = draft, j = job, m = exact row binding. */
final class CompanySheetUnavailableAccount {
    private CompanySheetUnavailableAccount() {}

    static final String ACCOUNT = """
        (a.status IS DISTINCT FROM 'CONNECTED' OR a.token_expires_at IS NULL
          OR a.token_expires_at<=now() OR nullif(btrim(a.access_token_encrypted),'') IS NULL
          OR EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
             AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')
             AND (a.last_connected_at IS NULL OR h.changed_at>=a.last_connected_at)))
        """;

    static final String HELD_JOB = """
        s.target_platform='THREADS' AND m.job_id=j.id AND j.post_id=d.post_id
        AND j.status IN ('PENDING','FAILED','NEEDS_REVIEW') AND j.locked_until IS NULL
        AND EXISTS(SELECT 1 FROM posts p WHERE p.id=j.post_id AND p.workspace_id=s.workspace_id)
        AND NOT EXISTS(SELECT 1 FROM publishing_jobs x WHERE x.post_id=j.post_id AND x.id<>j.id)
        AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks x WHERE x.post_id=j.post_id)
        AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id AND pa.status='PROCESSING')
        AND NOT EXISTS(SELECT 1 FROM company_sheet_threads_parts lp WHERE lp.job_id=j.id AND lp.state='PROCESSING')
        AND EXISTS(SELECT 1 FROM social_accounts a WHERE a.id=j.social_account_id
           AND a.platform='THREADS' AND a.workspace_id=s.workspace_id AND
        """ + ACCOUNT + ")";
}
