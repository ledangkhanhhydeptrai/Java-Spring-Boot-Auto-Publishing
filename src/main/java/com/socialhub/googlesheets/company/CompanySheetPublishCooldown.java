package com.socialhub.googlesheets.company;

import org.springframework.jdbc.core.JdbcTemplate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Each registered Threads Brand/Sheet has a minimum gap after confirmed publication.
 * Use the durable provider-success timestamp, not scheduling, claim or Sheet writeback time.
 * The dispatcher also rechecks this under the existing source-row lock before claim. */
final class CompanySheetPublishCooldown {
    private CompanySheetPublishCooldown() {}

    static final String NEXT_DUE_SQL = """
        SELECT max(j.published_at) + interval '10 minutes'
        FROM company_sheet_dispatch_jobs m
        JOIN company_sheet_sources s ON s.id=m.source_id
        JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number
        JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
        WHERE s.id=? AND s.target_platform='THREADS'
          AND j.status='PUBLISHED'
          AND j.published_at > clock_timestamp()-interval '10 minutes'
        """;

    /** Null means there is no recent confirmed publication for this source. */
    static OffsetDateTime nextDue(JdbcTemplate db, UUID source) {
        return db.queryForObject(NEXT_DUE_SQL, OffsetDateTime.class, source);
    }
}
