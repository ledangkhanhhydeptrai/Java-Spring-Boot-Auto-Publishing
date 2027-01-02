package com.socialhub.googlesheets.company;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Shared Brand cooldown and source-specific publishing goals.
 * <p>
 * Goal windows use Vietnam local time.
 * Existing shared Brand intervals retain their precedence.
 */
final class CompanySheetPublishCooldown {

    private CompanySheetPublishCooldown() {
    }

    static final String NEXT_DUE_SQL = """
            WITH anchor AS (
                SELECT
                    s.id,
                    coalesce(s.republish_root_id,s.id) AS root_id,
                    s.workspace_id,
                    s.brand_name,
                    i.gap_minutes,
                    COALESCE(
                        i.gap_minutes * 60,
                        g.gap_seconds,
                        600
                    ) AS gap_seconds,
                    CASE
                        WHEN i.gap_minutes IS NULL
                        THEN g.start_time
                    END AS start_time,
                    CASE
                        WHEN i.gap_minutes IS NULL
                        THEN g.end_time
                    END AS end_time,
                    CASE
                        WHEN i.gap_minutes IS NULL
                        THEN g.daily_limit
                    END AS daily_limit,
                    clock_timestamp() AS checked_at
                FROM company_sheet_sources s
                LEFT JOIN company_sheet_brand_intervals i
                    ON i.workspace_id = s.workspace_id
                   AND i.brand_name = s.brand_name
                LEFT JOIN company_sheet_brand_publish_goals g
                    ON g.source_id = s.id
                WHERE s.id = ?
                  AND s.target_platform = 'THREADS'
            ),
            bounds AS (
                SELECT
                    a.*,
                    (
                        a.checked_at
                        AT TIME ZONE 'Asia/Ho_Chi_Minh'
                    )::date AS local_day
                FROM anchor a
            ),
            windows AS (
                SELECT
                    b.*,
                    (
                        b.local_day + b.start_time
                    ) AT TIME ZONE 'Asia/Ho_Chi_Minh'
                        AS window_start,
                    (
                        b.local_day + b.end_time
                    ) AT TIME ZONE 'Asia/Ho_Chi_Minh'
                        AS window_end,
                    (
                        (b.local_day + 1) + b.start_time
                    ) AT TIME ZONE 'Asia/Ho_Chi_Minh'
                        AS tomorrow_start,
                    b.local_day::timestamp
                        AT TIME ZONE 'Asia/Ho_Chi_Minh'
                        AS day_start,
                    (b.local_day + 1)::timestamp
                        AT TIME ZONE 'Asia/Ho_Chi_Minh'
                        AS day_end
                FROM bounds b
            ),
            receipts AS (
                SELECT
                    j.id AS job_id,
                    coalesce(s.republish_root_id,s.id) AS root_id,
                    receipt.published_at,
                    receipt.main_post
                FROM windows a
                JOIN company_sheet_sources s
                    ON s.workspace_id = a.workspace_id
                   AND s.target_platform = 'THREADS'
                   AND (
                        coalesce(s.republish_root_id,s.id) = a.root_id
                        OR (
                            a.gap_minutes IS NOT NULL
                            AND s.brand_name = a.brand_name
                        )
                   )
                JOIN company_sheet_dispatch_jobs m
                    ON m.source_id = s.id
                JOIN company_sheet_draft_rows d
                    ON d.source_id = m.source_id
                   AND d.source_row_number = m.source_row_number
                JOIN publishing_jobs j
                    ON j.id = m.job_id
                   AND j.post_id = d.post_id
                CROSS JOIN LATERAL (
                    SELECT
                        j.published_at,
                        true AS main_post
                    WHERE j.status = 'PUBLISHED'
            
                    UNION ALL
            
                    SELECT
                        lp.published_at,
                        false AS main_post
                    FROM company_sheet_threads_parts lp
                    WHERE lp.job_id = j.id
                      AND lp.state = 'PUBLISHED'
                ) receipt
                WHERE receipt.published_at IS NOT NULL
                  AND receipt.published_at >= LEAST(
                        a.day_start,
                        a.checked_at - make_interval(
                            secs => a.gap_seconds
                        )
                  )
            ),
            stats AS (
                SELECT
                    a.*,
                    (
                        SELECT max(
                            r.published_at + make_interval(
                                secs => a.gap_seconds
                            )
                        )
                        FROM receipts r
                        WHERE r.published_at >
                            a.checked_at - make_interval(
                                secs => a.gap_seconds
                            )
                    ) AS cooldown_due,
                    (
                        SELECT count(DISTINCT r.job_id)
                        FROM receipts r
                        WHERE r.root_id = a.root_id
                          AND r.main_post = true
                          AND r.published_at >= a.day_start
                          AND r.published_at < a.day_end
                    ) AS published_today
                FROM windows a
            ),
            slots AS (
                SELECT st.*,
                    EXTRACT(EPOCH FROM (st.window_end - st.window_start))
                        / NULLIF(st.daily_limit, 0) AS slot_seconds,
                    (SELECT max(r.published_at) FROM receipts r
                     WHERE r.published_at >= st.checked_at - INTERVAL '1 day') AS last_receipt
                FROM stats st
            ),
            candidate AS (
                SELECT sl.*,
                    GREATEST(sl.window_start,
                        CASE WHEN sl.last_receipt >= sl.window_start THEN
                            sl.window_start + make_interval(secs => (
                                (FLOOR(EXTRACT(EPOCH FROM (sl.last_receipt - sl.window_start))
                                    / NULLIF(sl.slot_seconds, 0)) + 1) * sl.slot_seconds
                            )::double precision)
                        END,
                        sl.last_receipt + INTERVAL '10 minutes') AS earliest_due
                FROM slots sl
            )
            SELECT CASE
                WHEN daily_limit IS NULL OR start_time IS NULL OR end_time IS NULL
                    THEN cooldown_due
                WHEN published_today >= daily_limit OR checked_at >= window_end
                    OR earliest_due >= window_end
                    THEN GREATEST(tomorrow_start, last_receipt + INTERVAL '10 minutes')
                WHEN earliest_due > checked_at THEN earliest_due
                ELSE NULL
            END
            FROM candidate
            """;

    static OffsetDateTime nextDue(
            JdbcTemplate db,
            UUID source
    ) {
        return db.query(
                        NEXT_DUE_SQL,
                        (r, n) -> r.getObject(
                                1,
                                OffsetDateTime.class
                        ),
                        source
                ).stream()
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * Transaction-only lock, acquired before
     * source/dispatch row locks.
     */
    static void lockBrand(
            JdbcTemplate db,
            UUID workspace,
            String brand
    ) {
        db.queryForList("""
                        SELECT pg_advisory_xact_lock(
                            hashtextextended(
                                'company-threads-brand:'
                                || CAST(? AS text)
                                || ':'
                                || CAST(? AS text),
                                0
                            )
                        )
                        """,
                workspace,
                brand
        );
    }

    record BrandKey(UUID workspace, String name) {
    }

    static BrandKey lockForJob(
            JdbcTemplate db,
            UUID job
    ) {
        var keys = db.query("""
                        SELECT
                            s.workspace_id,
                            s.brand_name
                        FROM company_sheet_dispatch_jobs m
                        JOIN company_sheet_sources s
                            ON s.id = m.source_id
                        WHERE m.job_id = ?
                          AND s.target_platform = 'THREADS'
                        """,
                (r, n) -> new BrandKey(
                        r.getObject(1, UUID.class),
                        r.getString(2)
                ),
                job
        );

        if (keys.size() != 1) {
            throw CompanySheetDispatchGuard.conflict(
                    "SOURCE_CHANGED"
            );
        }

        BrandKey key = keys.getFirst();

        lockBrand(
                db,
                key.workspace(),
                key.name()
        );

        return key;
    }

    static boolean sameBrand(
            JdbcTemplate db,
            UUID source,
            BrandKey key
    ) {
        return Boolean.TRUE.equals(
                db.queryForObject("""
                                SELECT EXISTS (
                                    SELECT 1
                                    FROM company_sheet_sources
                                    WHERE id = ?
                                      AND workspace_id = ?
                                      AND brand_name = ?
                                      AND target_platform = 'THREADS'
                                )
                                """,
                        Boolean.class,
                        source,
                        key.workspace(),
                        key.name()
                )
        );
    }

    /**
     * Prevent overlapping provider claims for
     * shared Brand intervals or source-specific goals.
     */
    static boolean sharedBrandBusy(
            JdbcTemplate db,
            UUID source
    ) {
        return Boolean.TRUE.equals(
                db.queryForObject("""
                                SELECT EXISTS (
                                    SELECT 1
                                    FROM company_sheet_sources anchor
                                    LEFT JOIN company_sheet_brand_intervals i
                                        ON i.workspace_id = anchor.workspace_id
                                       AND i.brand_name = anchor.brand_name
                                    LEFT JOIN company_sheet_brand_publish_goals g
                                        ON g.source_id = anchor.id
                                    JOIN company_sheet_sources s
                                        ON s.workspace_id = anchor.workspace_id
                                       AND s.target_platform = 'THREADS'
                                       AND (
                                            (
                                                i.gap_minutes IS NOT NULL
                                                AND s.brand_name = anchor.brand_name
                                            )
                                            OR (
                                                i.gap_minutes IS NULL
                                                AND g.daily_limit IS NOT NULL
                                                AND s.id = anchor.id
                                            )
                                       )
                                    JOIN company_sheet_dispatch_jobs m
                                        ON m.source_id = s.id
                                    JOIN publishing_jobs j
                                        ON j.id = m.job_id
                                    WHERE anchor.id = ?
                                      AND anchor.target_platform = 'THREADS'
                                      AND j.status = 'PROCESSING'
                                )
                                """,
                        Boolean.class,
                        source
                )
        );
    }
}
