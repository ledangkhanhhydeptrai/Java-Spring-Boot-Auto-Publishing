package com.socialhub.automation.ratelimit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.UUID;

/** Local admission guard, not Meta quota verification. Call inside the existing claim transaction,
 * after claiming the row and before inserting the attempt. A denial MUST roll back the claim.
 * Uses the existing attempt ledger; no new table or retry path. */
public final class PublishingClaimGuard {
    private PublishingClaimGuard() {}
    public enum Decision { ALLOWED, INVALID_SCOPE, BUSY, OUTCOME_REVIEW, COOLDOWN, UNSAFE_TRANSACTION }
    private record Identity(String platform, String externalId) {}

    public static Decision check(JdbcTemplate db, UUID jobId) {
        return check(db,jobId,false);
    }
    public static Decision checkCompanyFanpage(JdbcTemplate db,UUID jobId){return check(db,jobId,true);}
    private static Decision check(JdbcTemplate db,UUID jobId,boolean companyFanpage) {
        if (jobId == null || !TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) return Decision.UNSAFE_TRANSACTION;
        // Fresh committed state is required after the nonblocking advisory lock is acquired.
        if (!"read committed".equals(db.queryForObject("SHOW transaction_isolation", String.class)))
            return Decision.UNSAFE_TRANSACTION;
        var identities = db.query("""
                SELECT a.platform,a.external_account_id FROM publishing_jobs j
                JOIN social_accounts a ON a.id=j.social_account_id
                JOIN posts p ON p.id=j.post_id AND p.workspace_id=a.workspace_id
                WHERE j.id=? AND j.status='PROCESSING' AND a.status='CONNECTED'
                  AND a.platform IN ('FACEBOOK_PAGE','THREADS')
                  AND a.external_account_id ~ '^[0-9]+$'
                """, (r,n)->new Identity(r.getString(1),r.getString(2)),jobId);
        if (identities.size()!=1) return Decision.INVALID_SCOPE;
        var identity=identities.getFirst();
        if ("FACEBOOK_PAGE".equals(identity.platform())) {
            boolean company=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN company_sheet_draft_rows d ON d.post_id=j.post_id WHERE j.id=?)
                """,Boolean.class,jobId));
            if(company!=companyFanpage)return Decision.INVALID_SCOPE;
        } else if(companyFanpage) return Decision.INVALID_SCOPE;
        // Same external identity across local account records uses the same lock.
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 347001::bigint))", Boolean.class,
                "socialhub:meta-admission:"+identity.platform()+":"+identity.externalId()))) return Decision.BUSY;
        Boolean unresolved=db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM publishing_jobs j
                JOIN social_accounts a ON a.id=j.social_account_id
                WHERE a.platform=? AND a.external_account_id=? AND j.id<>?
                  AND j.status IN ('PROCESSING','NEEDS_REVIEW'))
                """, Boolean.class,identity.platform(),identity.externalId(),jobId);
        if (!Boolean.FALSE.equals(unresolved)) return Decision.OUTCOME_REVIEW;
        // Count attempts, not successful posts. A rolling window cannot burst at a minute boundary.
        Boolean recent=db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM publishing_attempts pa
                JOIN publishing_jobs j ON j.id=pa.publishing_job_id
                JOIN social_accounts a ON a.id=j.social_account_id
                WHERE a.platform=? AND a.external_account_id=?
                  AND pa.started_at>clock_timestamp()-CASE WHEN (EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs cd WHERE cd.job_id=j.id)
                     OR EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs cd WHERE cd.job_id=?))
                    THEN interval '5 minutes' ELSE interval '60 seconds' END)
                """, Boolean.class,identity.platform(),identity.externalId(),jobId);
        return Boolean.FALSE.equals(recent)?Decision.ALLOWED:Decision.COOLDOWN;
    }
}
