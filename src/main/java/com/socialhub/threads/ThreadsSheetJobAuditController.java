package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Read-only with respect to publishing jobs, posts and remote publishing. Sync refreshes staging only.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/threads/sheet-job-audit")
public class ThreadsSheetJobAuditController {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsSyncService sync;

    public ThreadsSheetJobAuditController(JdbcTemplate db, AccessService access, GoogleSheetsSyncService sync) {
        this.db = db;
        this.access = access;
        this.sync = sync;
    }

    public record Request(String spreadsheetUrl) {
    }

    public record Item(int row, String bucket, int jobs, String jobStatus, String sheetStatus, String sheetDate,
                       String scheduledAt, String comparison, String review) {
    }

    public record Report(int sheetRows, Map<String, Integer> buckets, Map<String, Integer> existingJobStates,
                         Map<String, Integer> dateChecks, List<Item> rows, String checkedAt) {
    }

    record Input(int row, boolean hasLink, boolean eligible, String sheetStatus, String sheetDate, int sheetMatches,
                 int linkedMatches, int jobCount, String jobStatus, boolean linkedJob, OffsetDateTime scheduled,
                 boolean externalEvidence, int attempts, boolean accountConnected) {
    }

    @PostMapping
    public Report audit(@PathVariable UUID workspaceId, @RequestBody Request request) {
        access.admin(workspaceId);
        if (request == null || request.spreadsheetUrl() == null || request.spreadsheetUrl().length() > 2048)
            throw conflict("Registered Google Sheets URL required");
        String url = request.spreadsheetUrl().trim();
        var m = URL.matcher(url);
        var g = GID.matcher(url);
        if (!m.matches() || !g.find()) throw conflict("Registered tab URL with gid required");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw conflict("Conflicting tab gid");
        var connections = db.query("""
                SELECT c.id FROM google_sheet_connections c WHERE c.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=?
                  AND EXISTS(SELECT 1 FROM google_sheet_import_links l WHERE l.connection_id=c.id AND l.workspace_id=c.workspace_id AND l.enabled=TRUE)
                  AND (c.threads_isolated OR NOT EXISTS(SELECT 1 FROM google_sheet_connections isolated
                    WHERE isolated.workspace_id=c.workspace_id AND isolated.spreadsheet_id=c.spreadsheet_id
                      AND isolated.tab_gid=c.tab_gid AND isolated.threads_isolated))
                """, (rs, n) -> rs.getObject(1, UUID.class), workspaceId, m.group(1), gid);
        if (connections.size() != 1) throw conflict("Sheet must be registered and linked");
        UUID connection = connections.getFirst();
        var refreshed = sync.syncNow(workspaceId, connection);
        if (!"SYNCED".equals(refreshed.status())) throw conflict("Sheet sync not confirmed");
        List<Input> rows = db.query("""
                WITH sheet AS (
                  SELECT s.*,count(*) OVER(PARTITION BY s.content) AS matches
                  FROM google_sheet_staged_rows s WHERE s.connection_id=? AND s.present_in_sheet=TRUE
                ), linked AS (
                  SELECT p.content,count(*) AS matches,array_agg(p.id) AS post_ids
                  FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                  JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                  WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled=TRUE GROUP BY p.content
                ), jobs AS (
                  SELECT p.content,count(*) AS job_count,
                    (array_agg(j.status ORDER BY j.id))[1] AS job_status,
                    (array_agg(j.post_id ORDER BY j.id))[1] AS post_id,
                    (array_agg(j.scheduled_at ORDER BY j.id))[1] AS scheduled_at,
                    bool_or(j.external_post_id IS NOT NULL OR j.published_url IS NOT NULL OR j.published_at IS NOT NULL) AS evidence,
                    max(j.attempt_count) AS attempts,
                    bool_and(a.status='CONNECTED' AND COALESCE(a.token_expires_at>now(),FALSE)) AS connected
                  FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
                  JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=p.workspace_id
                  WHERE p.workspace_id=? AND a.platform='THREADS' GROUP BY p.content
                ) SELECT s.source_row_number,COALESCE(btrim(s.source_published_url),'')<>'' AS has_link,
                  s.publish_eligible,s.source_status,s.source_publish_date,s.matches AS sheet_matches,
                  COALESCE(l.matches,0) AS linked_matches,COALESCE(j.job_count,0) AS job_count,j.job_status,
                  COALESCE(j.post_id=ANY(l.post_ids),FALSE) AS linked_job,j.scheduled_at,
                  COALESCE(j.evidence,FALSE) AS evidence,COALESCE(j.attempts,0) AS attempts,COALESCE(j.connected,FALSE) AS connected
                FROM sheet s LEFT JOIN linked l ON l.content=s.content LEFT JOIN jobs j ON j.content=s.content
                ORDER BY s.source_row_number
                """, (rs, n) -> new Input(rs.getInt("source_row_number"), rs.getBoolean("has_link"), rs.getBoolean("publish_eligible"), rs.getString("source_status"), rs.getString("source_publish_date"), rs.getInt("sheet_matches"), rs.getInt("linked_matches"), rs.getInt("job_count"), rs.getString("job_status"), rs.getBoolean("linked_job"), rs.getObject("scheduled_at", OffsetDateTime.class), rs.getBoolean("evidence"), rs.getInt("attempts"), rs.getBoolean("connected")), connection, connection, workspaceId, workspaceId);
        if (rows.size() != refreshed.readRows()) throw conflict("Sheet staging changed during audit; refresh again");
        Instant now = Instant.now();
        return report(rows, now);
    }

    static Report report(List<Input> inputs, Instant now) {
        Map<String, Integer> buckets = new LinkedHashMap<>(), states = new LinkedHashMap<>(), dates = new LinkedHashMap<>();
        List<Item> rows = new ArrayList<>();
        for (Input input : inputs) {
            Item item = classify(input, now);
            rows.add(item);
            buckets.merge(item.bucket(), 1, Integer::sum);
            if (item.bucket().equals("EXISTING_JOB")) {
                states.merge(item.jobStatus(), 1, Integer::sum);
                dates.merge(item.comparison(), 1, Integer::sum);
            }
        }
        return new Report(rows.size(), buckets, states, dates, List.copyOf(rows), now.toString());
    }

    static Item classify(Input r, Instant now) {
        // Same precedence as 3.0B diagnostics, but explicitly separate G/content and existing jobs.
        String bucket = r.hasLink() ? "HAS_H" : !r.eligible() ? "G_OR_CONTENT" : r.jobCount() > 0 ? "EXISTING_JOB" : "NO_JOB";
        String status = r.jobCount() == 0 ? "NO_JOB" : r.jobCount() > 1 ? "MULTIPLE_JOBS" : Objects.toString(r.jobStatus(), "UNKNOWN");
        String comparison = r.jobCount() == 1 ? compare(r.sheetDate(), r.scheduled()) : "NOT_COMPARABLE";
        String review;
        if (r.hasLink()) review = "KEEP_H";
        else if (r.sheetMatches() != 1 || r.linkedMatches() != 1 || (r.jobCount() == 1 && !r.linkedJob()))
            review = "AMBIGUOUS_MAPPING";
        else if (r.jobCount() > 1) review = "MULTIPLE_JOBS";
        else if (status.equals("PUBLISHED")) review = "PUBLISHED_WITHOUT_H";
        else if (status.equals("PROCESSING") || status.equals("NEEDS_REVIEW")) review = "REVIEW_ONLY";
        else if (r.externalEvidence()) review = "EXTERNAL_EVIDENCE";
        else if (!r.eligible()) review = "CHECK_G_CONTENT";
        else if (r.jobCount() == 0) review = "NO_JOB";
        else if (!status.equals("PENDING") || r.attempts() != 0) review = "REVIEW_ONLY";
        else if (!r.accountConnected()) review = "ACCOUNT_REVIEW";
        else if (!comparison.equals("EXACT_TIME") && !comparison.equals("DATE_ONLY_MATCH")) review = "SCHEDULE_REVIEW";
        else if (!r.scheduled().toInstant().isAfter(now)) review = "DUE_OR_OVERDUE";
        else review = "FUTURE_PENDING";
        return new Item(r.row(), bucket, r.jobCount(), status, Objects.toString(r.sheetStatus(), ""), Objects.toString(r.sheetDate(), ""), r.scheduled() == null || r.jobCount() != 1 ? null : r.scheduled().atZoneSameInstant(ZONE).toLocalDateTime().toString(), comparison, review);
    }

    static String compare(String raw, OffsetDateTime scheduled) {
        if (raw == null || raw.isBlank()) return "MISSING_F";
        String v = raw.trim();
        if (!v.matches("(?:\\d{1,2}/\\d{1,2}/\\d{4}|\\d{4}-\\d{2}-\\d{2})(?:[ T]\\d{1,2}:\\d{2}(?::\\d{2})?)?"))
            return "INVALID_F";
        try {
            String[] p = v.split("[ T]", 2);
            LocalDate date = p[0].contains("/") ? LocalDate.parse(p[0], DateTimeFormatter.ofPattern("d/M/uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)) : LocalDate.parse(p[0]);
            LocalTime time = p.length == 2 ? LocalTime.parse(p[1], DateTimeFormatter.ofPattern("H:mm[:ss]", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)) : null;
            if (scheduled == null) return "MISSING_JOB_TIME";
            LocalDateTime local = scheduled.atZoneSameInstant(ZONE).toLocalDateTime();
            if (!date.equals(local.toLocalDate())) return "DATE_MISMATCH";
            if (time == null) return "DATE_ONLY_MATCH";
            return time.equals(local.toLocalTime()) ? "EXACT_TIME" : "TIME_MISMATCH";
        } catch (DateTimeException e) {
            return "INVALID_F";
        }
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }
}
