package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.security.AccessService;
import com.socialhub.grouppublishingtask.dispatch.GroupSheetConfirmedExecution;
import com.socialhub.grouppublishingtask.excel.GroupSheetWritebackController;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.regex.Pattern;
import java.text.Normalizer;

/**
 * Read-only sheet audit; never creates, binds, claims or publishes Group tasks.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/group/sheet-audit")
public class GroupSheetAuditController {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsPreviewService sheets;
    private final GroupSheetConfirmedExecution execution;
    private final GroupSheetWritebackController writeback;

    public GroupSheetAuditController(JdbcTemplate db, AccessService access, GoogleSheetsPreviewService sheets,
                                     GroupSheetConfirmedExecution execution, GroupSheetWritebackController writeback) {
        this.db = db;
        this.access = access;
        this.sheets = sheets;
        this.execution = execution;
        this.writeback = writeback;
    }

    public record Request(String spreadsheetUrl) {
    }

    record Target(UUID connectionId, UUID groupId, String tab, String name, String externalId,
                  boolean writebackEnabled) {
    }

    record Task(String content, String status, String approval, boolean mapped, boolean accountKnown, UUID taskId,
                UUID postId) {
        Task(String content, String status, String approval, boolean mapped, boolean accountKnown) {
            this(content, status, approval, mapped, accountKnown, null, null);
        }
    }

    record SheetRow(int row, String content, String link, List<String> media) {
        SheetRow(int row, String content, String link) {
            this(row, content, link, List.of());
        }
    }

    public record Detail(int row, String reason) {
    }

    public record Report(int total, Map<String, Integer> counts, List<Detail> examples, UUID connectionId, UUID groupId,
                         String groupName, boolean writebackEnabled, GroupSheetConfirmedExecution.Prepared candidate) {
    }

    @PostMapping("/preview")
    public Report preview(@PathVariable UUID workspaceId, @RequestBody Request req) {
        access.admin(workspaceId);
        if (req == null || req.spreadsheetUrl() == null || req.spreadsheetUrl().length() > 2048)
            throw bad("Dán link tab Google Sheets đã kết nối.");
        String url = req.spreadsheetUrl().trim();
        var m = URL.matcher(url);
        var g = GID.matcher(url);
        if (!m.matches() || !g.find()) throw bad("Link Google Sheets phải có gid của tab.");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw bad("Link có gid không nhất quán.");
        var targets = db.query("""
                SELECT c.id,b.facebook_group_id,c.tab_name,g.name,g.external_group_id,c.writeback_enabled
                FROM google_sheet_connections c
                JOIN group_sheet_writeback_targets b ON b.connection_id=c.id AND b.workspace_id=c.workspace_id
                  AND b.spreadsheet_id=c.spreadsheet_id AND b.tab_name=c.tab_name
                JOIN facebook_groups g ON g.id=b.facebook_group_id AND g.workspace_id=c.workspace_id
                WHERE c.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=? AND NOT c.threads_isolated AND c.sync_status='SYNCED'
                  AND g.external_group_id ~ '^[0-9]+$'
                  AND EXISTS(SELECT 1 FROM google_sheet_import_links l WHERE l.connection_id=c.id AND l.workspace_id=c.workspace_id AND l.enabled=TRUE)
                """, (rs, n) -> new Target(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6)), workspaceId, m.group(1), gid);
        if (targets.size() != 1) throw bad("Admin cần lưu đúng một liên kết Google Sheets – Group trước khi kiểm tra.");
        var target = targets.getFirst();
        if (target.tab() == null || target.tab().isBlank() || target.tab().length() > 80 || target.tab().contains("'") || target.tab().contains("\n") || target.tab().contains("\r"))
            throw bad("Tên tab chưa hợp lệ.");
        List<SheetRow> rows = new ArrayList<>();
        for (int start = 1; start <= 10001; start += 200) {
            int end = Math.min(start + 199, 10002);
            var page = sheets.preview(workspaceId, new GoogleSheetsDto.PreviewRequest(url, "'" + target.tab() + "'!A" + start + ":L" + end));
            for (var row : page.rows()) {
                var cells = row.cells();
                if (row.rowNumber() == 1) {
                    if (!normalize(cell(cells, 1)).equals("noi dung") || !(cell(cells, 11).isBlank() || normalize(cell(cells, 11)).equals("link facebook group")))
                        throw bad("Cột B/L không đúng mẫu Nội dung/Link Facebook Group.");
                    continue;
                }
                if (cells.stream().allMatch(String::isBlank)) continue;
                if (row.rowNumber() > 10001) throw bad("Bảng vượt phạm vi kiểm tra 10.000 dòng.");
                rows.add(new SheetRow(row.rowNumber(), cell(cells, 1), cell(cells, 11), GroupSheetConfirmedExecution.mediaUrls(cell(cells, 3), cell(cells, 4))));
            }
            if (page.returnedRows() < end - start + 1) break;
        }
        var tasks = db.query("""
                WITH linked AS (
                  SELECT DISTINCT p.id,p.content,p.approval_status
                  FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                  JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                  WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled=TRUE
                )
                SELECT p.content,t.status,p.approval_status,(b.task_id IS NOT NULL),
                  COALESCE(a.provider_status='running' AND NOT a.provider_locked AND NOT a.paused,FALSE),t.id,p.id
                FROM linked p JOIN group_publishing_tasks t ON t.post_id=p.id
                LEFT JOIN group_unipile_task_accounts b ON b.task_id=t.id AND b.workspace_id=?
                LEFT JOIN group_unipile_accounts a ON a.workspace_id=b.workspace_id AND a.account_id=b.account_id
                WHERE t.facebook_group_id=?
                """, (rs, n) -> new Task(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5), rs.getObject(6, UUID.class), rs.getObject(7, UUID.class)), target.connectionId(), workspaceId, workspaceId, target.groupId());
        Map<String, List<Task>> index = new HashMap<>();
        for (var task : tasks) index.computeIfAbsent(task.content(), k -> new ArrayList<>()).add(task);
        Map<String, Integer> duplicates = new HashMap<>();
        for (var row : rows) duplicates.merge(row.content(), 1, Integer::sum);
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Detail> examples = new ArrayList<>();
        GroupSheetConfirmedExecution.Prepared candidate = null;
        for (var row : rows) {
            String reason = classify(row, duplicates.get(row.content()), index.getOrDefault(row.content(), List.of()), target.externalId());
            counts.merge(reason, 1, Integer::sum);
            if (candidate == null && "MAPPED_READY".equals(reason)) {
                var task = index.get(row.content()).getFirst();
                candidate = execution.prepare(workspaceId, target.connectionId(), target.groupId(), task.taskId(), row.row(), row.content(), row.media());
            }
            if (examples.size() < 30 && !Set.of("HAS_L", "MAPPED_READY").contains(reason))
                examples.add(new Detail(row.row(), reason));
        }
        return new Report(rows.size(), counts, examples, target.connectionId(), target.groupId(), target.name(), target.writebackEnabled(), candidate);
    }

    public record PublishRequest(String spreadsheetUrl, String previewToken, boolean confirmOne) {
    }

    public record PublishResult(String status, String permalink, String resultCode, String writebackStatus) {
    }

    @PostMapping("/publish-one")
    public PublishResult publishOne(@PathVariable UUID workspaceId, @RequestBody PublishRequest req) {
        access.admin(workspaceId);
        if (req == null || !req.confirmOne() || req.previewToken() == null || !req.previewToken().matches("[a-f0-9]{64}"))
            throw bad("Xác nhận đúng một bài đã xem trước.");
        var report = preview(workspaceId, new Request(req.spreadsheetUrl()));
        var c = report.candidate();
        if (c == null || !c.previewToken().equals(req.previewToken()))
            throw new ApiException(HttpStatus.CONFLICT, "Bài, media, tài khoản hoặc liên kết Sheet đã thay đổi. Kiểm tra lại; không gửi bài.");
        var result = execution.execute(workspaceId, report.groupId(), c);
        String state = "NOT_WRITTEN";
        if ("PUBLISHED".equals(result.status())) {
            state = "REVIEW";
            if (report.writebackEnabled() && result.permalink() != null && !result.permalink().isBlank()) {
                try {
                    // Only write via the existing per-row API if the original import row is also the exact live sheet row.
                    var imports = db.query("""
                            SELECT DISTINCT l.import_id FROM google_sheet_import_links l
                            JOIN excel_import_rows r ON r.import_id=l.import_id
                            WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled=TRUE
                              AND r.post_id=? AND r.source_row_number=?
                            """, (rs, n) -> rs.getObject(1, UUID.class), workspaceId, report.connectionId(), c.postId(), c.row());
                    if (imports.size() == 1) {
                        var written = writeback.write(workspaceId, imports.getFirst(), new GroupSheetWritebackController.Request(report.connectionId(), report.groupId(), c.row(), c.row(), 1, true));
                        if (!written.dryRun() && written.candidates() == 1 && written.blocked() == 0 && written.rows().size() == 1 && result.permalink().equals(written.rows().getFirst().publishedUrl())) {
                            if (written.written() == 1) state = "WRITTEN";
                            else if (written.alreadySynced() == 1) state = "ALREADY_CURRENT";
                        }
                    }
                } catch (RuntimeException ignored) { /* Publication is already confirmed; do not retry it. */ }
            }
        }
        return new PublishResult(result.status(), result.permalink(), result.resultCode(), state);
    }

    static String classify(SheetRow row, int duplicates, List<Task> matches, String groupId) {
        if (!row.link().isBlank())
            return row.link().matches("https://(?:www\\.)?facebook\\.com/groups/" + Pattern.quote(groupId) + "/(?:posts|permalink)/(?:[0-9]+|pfbid[A-Za-z0-9]+)/?") ? "HAS_L" : "LINK_REVIEW";
        if (row.content().isBlank()) return "NO_CONTENT";
        if (duplicates != 1 || matches.size() > 1) return "AMBIGUOUS";
        if (matches.isEmpty()) return "NO_TASK";
        var task = matches.getFirst();
        if ("PUBLISHED".equals(task.status())) return "PUBLISHED_NO_L";
        if (!Set.of("READY", "PENDING").contains(Objects.toString(task.status(), ""))) return "TASK_REVIEW";
        if (!task.mapped()) return "UNMAPPED";
        if (!task.accountKnown()) return "ACCOUNT_REVIEW";
        if (!"READY".equals(task.status()) || !"APPROVED".equals(task.approval())) return "APPROVAL_REVIEW";
        return "MAPPED_READY";
    }

    private static String cell(List<String> c, int i) {
        return i < c.size() ? c.get(i).trim() : "";
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replace('đ', 'd').replaceAll("\\s+", " ").trim();
    }

    private static ApiException bad(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, message);
    }
}
