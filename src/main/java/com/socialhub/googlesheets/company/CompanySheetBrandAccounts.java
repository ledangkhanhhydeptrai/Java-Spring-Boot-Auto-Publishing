package com.socialhub.googlesheets.company;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;

/** Explicit shareable assignments in the Company Sheet Threads workflow only. */
final class CompanySheetBrandAccounts {
    private CompanySheetBrandAccounts() {}
    // Account alias must expose workspace_id and external_account_id. Source is checked in the same workspace.
    static final String ALLOWED = """
        (NOT EXISTS (SELECT 1 FROM company_sheet_brand_accounts ba WHERE ba.workspace_id=a.workspace_id)
         OR EXISTS (SELECT 1 FROM company_sheet_brand_accounts ba JOIN company_sheet_sources bs
             ON bs.workspace_id=ba.workspace_id AND bs.brand_name=ba.brand_name
             WHERE bs.id=? AND bs.target_platform='THREADS' AND ba.workspace_id=a.workspace_id
               AND ba.external_account_id=a.external_account_id))
        """;

    static boolean configured(JdbcTemplate db, UUID source) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM company_sheet_sources s JOIN company_sheet_brand_accounts ba
              ON ba.workspace_id=s.workspace_id WHERE s.id=? AND s.target_platform='THREADS')
            """,Boolean.class,source));
    }

    static boolean hasGroup(JdbcTemplate db, UUID source) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM company_sheet_sources s JOIN company_sheet_brand_accounts ba
              ON ba.workspace_id=s.workspace_id AND ba.brand_name=s.brand_name
              WHERE s.id=? AND s.target_platform='THREADS')
            """,Boolean.class,source));
    }

    static void requireAccount(JdbcTemplate db, UUID source, UUID account) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM social_accounts a JOIN company_sheet_sources s
              ON s.workspace_id=a.workspace_id AND s.target_platform='THREADS'
              WHERE a.id=? AND s.id=? AND a.platform='THREADS' AND
            """ + ALLOWED + ")",Boolean.class,account,source,source)))
            throw CompanySheetDispatchGuard.conflict("BRAND_ACCOUNT_NOT_ASSIGNED");
    }

    static void requireJob(JdbcTemplate db, UUID source, UUID job) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
              JOIN company_sheet_sources s ON s.workspace_id=a.workspace_id
              WHERE j.id=? AND s.id=? AND a.platform='THREADS' AND s.target_platform='THREADS' AND
            """ + ALLOWED + ")",Boolean.class,job,source,source)))
            throw CompanySheetDispatchGuard.conflict("BRAND_ACCOUNT_NOT_ASSIGNED");
    }
}
