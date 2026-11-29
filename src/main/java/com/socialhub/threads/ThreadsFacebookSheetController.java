package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.googlesheets.service.GoogleSheetsWritebackService;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * One explicitly confirmed, independent Threads post. Never creates jobs or changes schedules.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/threads/independent-sheet-pilot")
public class ThreadsFacebookSheetController {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsSyncService sync;
    private final GoogleSheetsWritebackService writeback;
    private final ThreadsPublishingService publisher;
    private final boolean enabled;

    public ThreadsFacebookSheetController(JdbcTemplate db, AccessService access, GoogleSheetsSyncService sync,
                                          GoogleSheetsWritebackService writeback, ThreadsPublishingService publisher,
                                          @Value("${app.threads.sheet-pilot.enabled:false}") boolean enabled,
                                          @Value("${app.threads.manual-publishing-enabled:false}") boolean manual,
                                          @Value("${app.threads.publisher-enabled:false}") boolean scheduled,
                                          @Value("${app.automation.live.enabled:false}") boolean live,
                                          @Value("${app.publisher-enabled:false}") boolean facebook,
                                          @Value("${app.group.unipile-manual.enabled:false}") boolean groupManual,
                                          @Value("${app.group.unipile-pilot.enabled:false}") boolean groupPilot,
                                          @Value("${app.group.legacy-pilot.enabled:false}") boolean legacyGroup,
                                          @Value("${app.threads.auto-planner.enabled:false}") boolean planner,
                                          @Value("${APP_EXCEL_ORCHESTRATOR_WORKER_ENABLED:false}") boolean excelWorker,
                                          @Value("${app.google-sheets.auto-sync-worker-enabled:false}") boolean syncWorker,
                                          @Value("${app.google-sheets.writeback-worker-enabled:false}") boolean writebackWorker) {
        this.db = db;
        this.access = access;
        this.sync = sync;
        this.writeback = writeback;
        this.publisher = publisher;
        this.enabled = enabled && manual && !scheduled && !live && !facebook && !groupManual && !groupPilot && !legacyGroup && !planner && !excelWorker && !syncWorker && !writebackWorker;
    }

    public record Request(String spreadsheetUrl, String previewToken, boolean confirmOne) {
    }

    public record Preview(int sheetRows, int eligible, Integer row, String content, String account, int mediaCount,
                          String previewToken, boolean enabled, Map<String, Integer> reasons) {
    }

    public record Result(String status, String publishedUrl, String writebackStatus, String message) {
    }

    private record Connection(UUID id) {
    }

    private record Candidate(UUID jobId, UUID importId, int row, String content, String account,
                             UUID accountId, String rowHash, int mediaCount, String mediaHash) {
    }

    private record Plan(Connection connection, int rows, List<Candidate> candidates, Map<String, Integer> reasons) {
    }

    @PostMapping("/preview")
    public synchronized Preview preview(@PathVariable UUID workspaceId, @RequestBody Request req) {
        access.admin(workspaceId);
        Plan plan = plan(workspaceId, req);
        if (plan.candidates().isEmpty())
            return new Preview(plan.rows(), 0, null, null, null, 0, null, enabled, plan.reasons());
        Candidate c = plan.candidates().getFirst();
        return new Preview(plan.rows(), plan.candidates().size(), c.row(), c.content(), c.account(), c.mediaCount(), token(plan.connection(), c), enabled, plan.reasons());
    }

    @PostMapping("/start")
    public synchronized Result start(@PathVariable UUID workspaceId, @RequestBody Request req) {
        access.admin(workspaceId);
        if (!enabled) throw conflict("Sheet pilot disabled or another publisher is enabled");
        if (req == null || !req.confirmOne() || req.previewToken() == null)
            throw conflict("Preview and confirm exactly one post first");
        Plan plan = plan(workspaceId, req);
        if (plan.candidates().isEmpty()) throw conflict("No eligible existing Threads job; no job sent");
        Candidate c = plan.candidates().getFirst();
        if (!token(plan.connection(), c).equals(req.previewToken()))
            throw conflict("Source or selected job changed; preview again");
        // Rechecks approved content, account and sheet snapshot in the atomic claim.
        var result = publisher.publishFromIndependentSheet(c.jobId(), new ThreadsPublishingService.SheetSnapshot(c.importId(), plan.connection().id(), c.row(), c.rowHash(), c.accountId(), c.content(), c.mediaHash()));
        if (!"PUBLISHED".equals(result.status()))
            return new Result(result.status(), null, "NOT_WRITTEN", "Review the result before any further publishing");
        if (result.publishedUrl() == null || result.publishedUrl().isBlank())
            return new Result("PUBLISHED", null, "PERMALINK_PENDING", "Published; recover permalink without republishing");
        try {
            var report = writeback.writeNow(workspaceId, plan.connection().id(), c.importId(), c.row(), c.row(), 1, "THREADS");
            String state = report.conflicts() > 0 || !report.errors().isEmpty() || report.candidates() != 1 || report.rows().size() != 1 || !result.publishedUrl().equals(report.rows().getFirst().threadsUrl()) ? "REVIEW" : report.written() > 0 ? "WRITTEN" : report.unchanged() > 0 ? "ALREADY_CURRENT" : "REVIEW";
            return new Result("PUBLISHED", result.publishedUrl(), state, "Threads confirmed. Writeback is tracked separately.");
        } catch (RuntimeException e) {
            return new Result("PUBLISHED", result.publishedUrl(), "REVIEW", "Published. Writeback not confirmed; do not republish.");
        }
    }

    private Plan plan(UUID workspace, Request req) {
        if (req == null || req.spreadsheetUrl() == null || req.spreadsheetUrl().length() > 2048)
            throw conflict("Google Sheets URL with gid required");
        String url = req.spreadsheetUrl().trim();
        var m = URL.matcher(url);
        var gm = GID.matcher(url);
        if (!m.matches() || !gm.find()) throw conflict("Use the registered Google Sheets tab URL with gid");
        String gid = gm.group(1);
        while (gm.find()) if (!gid.equals(gm.group(1))) throw conflict("Conflicting tab gid");
        var connections = db.query("""
                SELECT id FROM google_sheet_connections c WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=?
                  AND tab_name IS NOT NULL AND btrim(tab_name)<>'' AND writeback_enabled=TRUE
                  AND EXISTS(SELECT 1 FROM google_sheet_import_links l WHERE l.connection_id=c.id AND l.workspace_id=c.workspace_id AND l.enabled=TRUE)
                """, (rs, n) -> new Connection(rs.getObject(1, UUID.class)), workspace, m.group(1), gid);
        if (connections.size() != 1)
            throw conflict("Sheet tab must already be registered, named, linked to imports and writeback enabled by admin");
        Connection connection = connections.getFirst();
        // Refresh from registered source; a failed read aborts, never uses a stale snapshot.
        var refreshed = sync.syncNow(workspace, connection.id());
        if (!"SYNCED".equals(refreshed.status())) throw conflict("Sheet sync not confirmed");
        List<Candidate> candidates = db.query("""
                WITH linked AS (
                    SELECT e.id AS import_id,p.id AS post_id,p.content,r.processing_status,
                           COUNT(*) OVER(PARTITION BY p.content) AS matches
                    FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                    WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled=TRUE
                ), sheet AS (
                    SELECT s.*,COUNT(*) OVER(PARTITION BY s.content) AS matches
                    FROM google_sheet_staged_rows s WHERE s.connection_id=? AND s.present_in_sheet=TRUE
                )
                SELECT j.id,l.import_id,s.source_row_number,p.content,a.display_name,a.id AS account_id,
                       s.row_hash,
                       (SELECT COUNT(*) FROM post_media m WHERE m.post_id=p.id) AS media_count,
                       COALESCE((SELECT string_agg(m.id::text || ':' || m.media_type || ':' || m.public_url, chr(10) ORDER BY m.display_order,m.id) FROM post_media m WHERE m.post_id=p.id),'') AS media_hash
                FROM sheet s JOIN linked l ON l.content=s.content AND l.matches=1 AND s.matches=1
                JOIN posts p ON p.id=l.post_id JOIN publishing_jobs j ON j.post_id=p.id
                JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=p.workspace_id
                WHERE p.workspace_id=? AND (l.processing_status IS NULL OR l.processing_status NOT LIKE 'SKIPPED_%') AND s.publish_eligible=TRUE AND COALESCE(btrim(s.source_published_url),'')=''
                  AND p.status IN ('READY','SCHEDULED') AND p.approval_status='APPROVED' AND char_length(p.content) BETWEEN 1 AND 500
                  AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now()
                  AND j.status='PENDING' AND j.attempt_count=0 AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs other JOIN social_accounts oa ON oa.id=other.social_account_id
                      JOIN posts op ON op.id=other.post_id WHERE other.id<>j.id AND oa.platform='THREADS' AND op.workspace_id=p.workspace_id AND op.content=p.content)
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs active WHERE active.social_account_id=a.id AND active.status IN ('PROCESSING','NEEDS_REVIEW'))
                  AND NOT EXISTS(SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)
                  AND NOT EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=p.id AND (m.media_type IS NULL OR m.public_url IS NULL OR
                      NOT ((m.media_type='IMAGE' AND m.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$') OR
                           (m.media_type IN ('VIDEO','REEL') AND m.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$'))))
                  AND ARRAY(SELECT btrim(u) FROM unnest(ARRAY[s.image_1,s.image_2]) u WHERE NULLIF(btrim(u),'') IS NOT NULL)
                      = ARRAY(SELECT btrim(m.public_url) FROM post_media m WHERE m.post_id=p.id ORDER BY m.display_order,m.id)
                  AND (NOT EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=p.id AND m.media_type IN ('VIDEO','REEL')) OR
                      (SELECT COUNT(*) FROM post_media m WHERE m.post_id=p.id)=1)
                ORDER BY s.source_row_number,j.id
                """, (rs, n) -> new Candidate(rs.getObject("id", UUID.class), rs.getObject("import_id", UUID.class), rs.getInt("source_row_number"), rs.getString("content"), rs.getString("display_name"), rs.getObject("account_id", UUID.class), rs.getString("row_hash"), rs.getInt("media_count"), rs.getString("media_hash")), connection.id(), workspace, connection.id(), workspace);
        Map<String, Integer> reasons = new LinkedHashMap<>();
        Set<Integer> readyRows = new HashSet<>();
        for (Candidate candidate : candidates)
            if (!readyRows.add(candidate.row())) throw conflict("Ambiguous candidate rows");
        var diagnostics = db.query("""
                WITH linked AS (
                    SELECT p.id AS post_id,p.content,COUNT(*) OVER(PARTITION BY p.content) AS matches
                    FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                    WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled=TRUE
                ), sheet AS (
                    SELECT s.*,COUNT(*) OVER(PARTITION BY s.content) AS matches FROM google_sheet_staged_rows s
                    WHERE s.connection_id=? AND s.present_in_sheet=TRUE
                ) SELECT s.source_row_number, CASE
                    WHEN COALESCE(btrim(s.source_published_url),'')<>'' THEN 'HAS_H'
                    WHEN s.publish_eligible IS NOT TRUE THEN 'SHEET_STATUS_OR_CONTENT'
                    WHEN s.matches<>1 OR l.post_id IS NULL THEN 'AMBIGUOUS_MAPPING'
                    WHEN EXISTS (SELECT 1 FROM publishing_jobs t JOIN social_accounts ta ON ta.id=t.social_account_id
                        WHERE t.post_id=l.post_id AND ta.platform='THREADS' AND ta.workspace_id=? AND (t.status='PUBLISHED' OR t.external_post_id IS NOT NULL OR t.published_at IS NOT NULL OR t.published_url IS NOT NULL)) THEN 'PUBLISHED_OR_RESULT_REVIEW'
                    WHEN NOT EXISTS (SELECT 1 FROM publishing_jobs t JOIN social_accounts ta ON ta.id=t.social_account_id
                        WHERE t.post_id=l.post_id AND ta.platform='THREADS' AND ta.workspace_id=?) THEN 'NO_THREADS_JOB'
                    ELSE 'OTHER_REVIEW' END AS reason
                    FROM sheet s LEFT JOIN linked l ON l.content=s.content AND l.matches=1
                    ORDER BY s.source_row_number
                """, (rs, n) -> Map.entry(rs.getInt("source_row_number"), rs.getString("reason")), connection.id(), workspace, connection.id(), workspace, workspace);
        if (diagnostics.size() != refreshed.readRows())
            throw conflict("Sheet changed during inspection; refresh again");
        for (var item : diagnostics) {
            String reason = item.getValue();
            if (readyRows.remove(item.getKey())) {
                if (!"OTHER_REVIEW".equals(reason))
                    throw conflict("Job or source changed during inspection; refresh again");
                reason = "READY_THREADS";
            }
            reasons.merge(reason, 1, Integer::sum);
        }
        if (!readyRows.isEmpty()) throw conflict("Candidate not in current sheet");
        return new Plan(connection, refreshed.readRows(), candidates, Map.copyOf(reasons));
    }

    private static String token(Connection connection, Candidate c) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest((connection.id() + "\u001f" + c).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }
}
