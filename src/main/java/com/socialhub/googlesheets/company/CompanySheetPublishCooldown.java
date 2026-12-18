package com.socialhub.googlesheets.company;

import org.springframework.jdbc.core.JdbcTemplate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Optional shared Brand gap; absent override retains the existing source-specific V84 pacing. */
final class CompanySheetPublishCooldown {
    private CompanySheetPublishCooldown() {}

    static final String NEXT_DUE_SQL = """
        WITH anchor AS (
          SELECT s.id,s.workspace_id,s.brand_name,i.gap_minutes,
                 coalesce(i.gap_minutes*60,g.gap_seconds,600) AS gap_seconds
          FROM company_sheet_sources s
          LEFT JOIN company_sheet_brand_intervals i ON i.workspace_id=s.workspace_id AND i.brand_name=s.brand_name
          LEFT JOIN company_sheet_brand_publish_goals g ON g.source_id=s.id
          WHERE s.id=? AND s.target_platform='THREADS'
        )
        SELECT max(receipt.published_at + make_interval(secs=>anchor.gap_seconds))
        FROM anchor
        JOIN company_sheet_sources s ON s.workspace_id=anchor.workspace_id AND s.target_platform='THREADS'
          AND (s.id=anchor.id OR (anchor.gap_minutes IS NOT NULL AND s.brand_name=anchor.brand_name))
        JOIN company_sheet_dispatch_jobs m ON m.source_id=s.id
        JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number
        JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
        CROSS JOIN LATERAL (
          SELECT j.published_at WHERE j.status='PUBLISHED'
          UNION ALL SELECT lp.published_at FROM company_sheet_threads_parts lp
            WHERE lp.job_id=j.id AND lp.state='PUBLISHED'
        ) receipt
        WHERE receipt.published_at > clock_timestamp()-make_interval(secs=>anchor.gap_seconds)
        """;

    static OffsetDateTime nextDue(JdbcTemplate db, UUID source) {
        return db.queryForObject(NEXT_DUE_SQL, OffsetDateTime.class, source);
    }

    /** Transaction-only lock, acquired before source/dispatch row locks by configuration and claim. */
    static void lockBrand(JdbcTemplate db, UUID workspace, String brand) {
        db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('company-threads-brand:' || CAST(? AS text) || ':' || CAST(? AS text),0))",
                workspace,brand);
    }
    record BrandKey(UUID workspace,String name){}
    static BrandKey lockForJob(JdbcTemplate db,UUID job){
        var keys=db.query("""
            SELECT s.workspace_id,s.brand_name FROM company_sheet_dispatch_jobs m
            JOIN company_sheet_sources s ON s.id=m.source_id
            WHERE m.job_id=? AND s.target_platform='THREADS'
            """,(r,n)->new BrandKey(r.getObject(1,UUID.class),r.getString(2)),job);
        if(keys.size()!=1)throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED");
        BrandKey key=keys.getFirst();
        lockBrand(db,key.workspace(),key.name());
        return key;
    }
    static boolean sameBrand(JdbcTemplate db,UUID source,BrandKey key){
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM company_sheet_sources WHERE id=? AND workspace_id=? AND brand_name=? AND target_platform='THREADS')
            """,Boolean.class,source,key.workspace(),key.name()));
    }

    /** A shared Brand cannot start a second provider claim while any of its jobs is in flight. */
    static boolean sharedBrandBusy(JdbcTemplate db, UUID source) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(
              SELECT 1 FROM company_sheet_sources anchor
              JOIN company_sheet_brand_intervals i ON i.workspace_id=anchor.workspace_id AND i.brand_name=anchor.brand_name
              JOIN company_sheet_sources s ON s.workspace_id=anchor.workspace_id AND s.brand_name=anchor.brand_name
                AND s.target_platform='THREADS'
              JOIN company_sheet_dispatch_jobs m ON m.source_id=s.id
              JOIN publishing_jobs j ON j.id=m.job_id
              WHERE anchor.id=? AND anchor.target_platform='THREADS' AND j.status='PROCESSING'
            )""",Boolean.class,source));
    }
}
