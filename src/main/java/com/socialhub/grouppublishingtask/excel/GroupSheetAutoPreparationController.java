package com.socialhub.grouppublishingtask.excel;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import com.socialhub.grouppublishingtask.dispatch.UnipileAccountService;
import com.socialhub.grouppublishingtask.dispatch.GroupSheetAutoRunner;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Sheet-scoped preview, planning, activation, pause and status. Remote I/O is performed by the dedicated runner.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/social-sheet/group")
public class GroupSheetAutoPreparationController {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private final AccessService access;
    private final JdbcTemplate db;
    private final GoogleSheetsSyncService sync;
    private final GroupSheetQuickPlanController planner;
    private final UnipileAccountService accounts;
    private final GroupWritebackTargetService writeback;
    private final TransactionTemplate tx;
    private final GroupSheetAutoRunner runner;

    public GroupSheetAutoPreparationController(AccessService access, JdbcTemplate db, GoogleSheetsSyncService sync, GroupSheetQuickPlanController planner, UnipileAccountService accounts, GroupWritebackTargetService writeback, TransactionTemplate tx, GroupSheetAutoRunner runner) {
        this.access = access;
        this.db = db;
        this.sync = sync;
        this.planner = planner;
        this.accounts = accounts;
        this.writeback = writeback;
        this.tx = tx;
        this.runner = runner;
    }

    public record Target(UUID id, String name) {
    }

    public record Request(String spreadsheetUrl, UUID facebookGroupId, Boolean confirmSchedule,
                          Boolean enableWriteback) {
    }

    public record ProviderRequest(UUID facebookGroupId) {
    }

    public record ProviderAccount(String name, String status, boolean administrator, boolean eligible, String note) {
    }

    public record ProviderReport(String state, String message, List<ProviderAccount> accounts) {
    }

    public record Result(String state, String message, String groupName, int scanned, int ready, int existing,
                         int blocked, boolean automaticPublishing, Map<String, Long> reasons, int deferred, int created,
                         OffsetDateTime firstScheduledAt, OffsetDateTime lastScheduledAt, boolean writebackBound) {
    }

    private static ApiException conflict(String s) {
        return new ApiException(HttpStatus.CONFLICT, s);
    }

    @GetMapping("/auto-targets")
    public List<Target> targets(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return db.query("SELECT id,name FROM facebook_groups WHERE workspace_id=? AND external_group_id ~ '^[0-9]+$' AND (group_url LIKE 'https://www.facebook.com/groups/%' OR group_url LIKE 'https://facebook.com/groups/%') ORDER BY name,id", (r, n) -> new Target(r.getObject(1, UUID.class), r.getString(2)), workspaceId);
    }

    public record SavedSelection(String spreadsheetUrl, UUID facebookGroupId) {
    }

    public record TaskCount(String status, long total) {
    }

    public record LiveStatus(String groupName, long total, long linksSaved, List<TaskCount> counts,
                             OffsetDateTime firstScheduledAt, OffsetDateTime lastScheduledAt,
                             boolean writebackBound, boolean automaticPublishing, String state, String message) {
    }

    /**
     * Restore only an unambiguous, previously enabled Sheet/Group binding.
     */
    @GetMapping("/auto-restore")
    public List<SavedSelection> restore(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return db.query("""
                SELECT c.spreadsheet_id,c.tab_gid,g.id
                  FROM google_sheet_connections c JOIN facebook_groups g ON g.workspace_id=c.workspace_id
                 WHERE c.workspace_id=? AND c.tab_gid ~ '^[0-9]+$'
                   AND c.spreadsheet_id ~ '^[A-Za-z0-9_-]{20,}$' AND g.external_group_id ~ '^[0-9]+$'
                   AND (g.group_url LIKE 'https://www.facebook.com/groups/%' OR g.group_url LIKE 'https://facebook.com/groups/%')
                   AND (EXISTS(SELECT 1 FROM group_sheet_writeback_targets b WHERE b.connection_id=c.id AND b.workspace_id=c.workspace_id AND b.facebook_group_id=g.id AND b.spreadsheet_id=c.spreadsheet_id AND b.tab_name=c.tab_name AND b.enabled=TRUE)
                     OR EXISTS(SELECT 1 FROM group_sheet_auto_runs r WHERE r.connection_id=c.id AND r.workspace_id=c.workspace_id AND r.facebook_group_id=g.id))
                 ORDER BY c.id,g.id LIMIT 2
                """, (rs, n) -> new SavedSelection("https://docs.google.com/spreadsheets/d/" + rs.getString(1) + "/edit?gid=" + rs.getString(2), rs.getObject(3, UUID.class)), workspaceId);
    }

    /**
     * Read-only database snapshot; never syncs Sheet, plans, approves or publishes.
     */
    @PostMapping("/auto-status")
    public LiveStatus status(@PathVariable UUID workspaceId, @RequestBody Request r) {
        access.admin(workspaceId);
        var scope = resolve(workspaceId, r);
        UUID c = scope.connection();
        var target = scope.target();
        UUID group = target.id();
        var rows = db.query("""
                SELECT t.status,COUNT(*) AS total,
                       COUNT(*) FILTER (WHERE t.status='PUBLISHED' AND NULLIF(BTRIM(t.published_url),'') IS NOT NULL) AS links,
                       MIN(t.scheduled_at) FILTER (WHERE t.status IN ('PENDING','READY')) AS first_at,
                       MAX(t.scheduled_at) FILTER (WHERE t.status IN ('PENDING','READY')) AS last_at
                  FROM group_publishing_tasks t JOIN posts p ON p.id=t.post_id AND p.workspace_id=?
                 WHERE t.facebook_group_id=? AND EXISTS (
                    SELECT 1 FROM google_sheet_import_links l
                    JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN excel_import_rows er ON er.import_id=e.id AND er.post_id=p.id
                    WHERE l.connection_id=? AND l.workspace_id=p.workspace_id AND l.enabled=TRUE)
                 GROUP BY t.status ORDER BY t.status
                """, (rs, n) -> new StatusRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getObject(4, OffsetDateTime.class), rs.getObject(5, OffsetDateTime.class)), workspaceId, group, c);
        var binding = writeback.get(workspaceId, c);
        var automation = runner.status(workspaceId, c, group);
        return new LiveStatus(target.name(), rows.stream().mapToLong(StatusRow::total).sum(), rows.stream().mapToLong(StatusRow::links).sum(),
                rows.stream().map(x -> new TaskCount(x.status(), x.total())).toList(),
                rows.stream().map(StatusRow::first).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null),
                rows.stream().map(StatusRow::last).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null),
                binding.enabled() && group.equals(binding.facebookGroupId()), automation.automaticPublishing(), automation.state(), automation.message());
    }

    private record Scope(UUID connection, Target target) {
    }

    private Scope resolve(UUID workspaceId, Request r) {
        if (r == null || r.spreadsheetUrl() == null || r.spreadsheetUrl().length() > 2048)
            throw conflict("Dán link Google Sheets có gid.");
        var m = URL.matcher(r.spreadsheetUrl().trim());
        var g = GID.matcher(r.spreadsheetUrl().trim());
        if (!m.matches() || !g.find()) throw conflict("Dán link Google Sheets có gid.");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw conflict("gid không nhất quán.");
        var connections = db.query("SELECT id FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=? AND NOT threads_isolated", (rs, n) -> rs.getObject(1, UUID.class), workspaceId, m.group(1), gid);
        if (connections.size() != 1) throw conflict("Tab chưa kết nối duy nhất trong workspace.");
        UUID c = connections.getFirst();
        var choices = targets(workspaceId);
        UUID group = r.facebookGroupId() == null && choices.size() == 1 ? choices.getFirst().id() : r.facebookGroupId();
        var target = choices.stream().filter(t -> t.id().equals(group)).findFirst().orElseThrow(() -> conflict("Chọn Group đích trong workspace."));
        return new Scope(c, target);
    }

    @PostMapping("/auto-start")
    public LiveStatus start(@PathVariable UUID workspaceId, @RequestBody Request r) {
        access.admin(workspaceId);
        if (r == null || !Boolean.TRUE.equals(r.confirmSchedule()) || !Boolean.TRUE.equals(r.enableWriteback()))
            throw conflict("Cần xác nhận đăng và ghi link L cho đúng Sheet/Group.");
        var scope = resolve(workspaceId, r);
        runner.start(workspaceId, scope.connection(), scope.target().id(), r.spreadsheetUrl().trim());
        return status(workspaceId, r);
    }

    @PostMapping("/auto-pause")
    public LiveStatus pause(@PathVariable UUID workspaceId, @RequestBody Request r) {
        access.admin(workspaceId);
        var scope = resolve(workspaceId, r);
        runner.pause(workspaceId, scope.connection(), scope.target().id());
        return status(workspaceId, r);
    }

    private record StatusRow(String status, long total, long links, OffsetDateTime first, OffsetDateTime last) {
    }

    @PostMapping("/auto-preview")
    public Result preview(@PathVariable UUID workspaceId, @RequestBody Request r) {
        return prepare(workspaceId, r, false);
    }

    @PostMapping("/auto-plan")
    public Result plan(@PathVariable UUID workspaceId, @RequestBody Request r) {
        if (r == null || !Boolean.TRUE.equals(r.confirmSchedule())) throw conflict("Cần xác nhận tạo task PENDING.");
        return prepare(workspaceId, r, true);
    }

    @PostMapping("/auto-provider-check")
    public ProviderReport provider(@PathVariable UUID workspaceId, @RequestBody ProviderRequest r) {
        access.admin(workspaceId);
        if (r == null || r.facebookGroupId() == null || targets(workspaceId).stream().noneMatch(t -> t.id().equals(r.facebookGroupId())))
            throw conflict("Group không thuộc workspace.");
        var results = new ArrayList<ProviderAccount>();
        for (var a : accounts.sync(workspaceId)) {
            if (!"running".equals(a.status()) || a.locked() || a.paused()) {
                results.add(new ProviderAccount(a.name(), a.status(), false, false, "Tài khoản chưa sẵn sàng hoặc đang tạm dừng"));
                continue;
            }
            try {
                var check = accounts.checkGroup(workspaceId, r.facebookGroupId(), a.id());
                results.add(new ProviderAccount(a.name(), a.status(), check.admin(), check.admin() && check.eligible(), check.membershipStatus()));
            } catch (ApiException unavailable) {
                results.add(new ProviderAccount(a.name(), a.status(), false, false, "Không xác nhận được quyền Group; kiểm tra cấu hình/provider"));
            }
        }
        return new ProviderReport("CHECKED_MANUAL_ONLY", "Đây là kiểm tra tài khoản và quyền Group, chưa cấp quyền production automation; không đăng bài.", List.copyOf(results));
    }

    private Result prepare(UUID workspaceId, Request r, boolean confirm) {
        access.admin(workspaceId);
        if (r == null || r.spreadsheetUrl() == null || r.spreadsheetUrl().length() > 2048)
            throw conflict("Dán link Google Sheets có gid.");
        var m = URL.matcher(r.spreadsheetUrl().trim());
        var g = GID.matcher(r.spreadsheetUrl().trim());
        if (!m.matches() || !g.find()) throw conflict("Dán link Google Sheets có gid.");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw conflict("gid không nhất quán.");
        var connections = db.query("SELECT id FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=? AND NOT threads_isolated", (rs, n) -> rs.getObject(1, UUID.class), workspaceId, m.group(1), gid);
        if (connections.size() != 1) throw conflict("Tab chưa kết nối duy nhất trong workspace.");
        UUID c = connections.getFirst();
        var choices = targets(workspaceId);
        UUID group = r.facebookGroupId() == null && choices.size() == 1 ? choices.getFirst().id() : r.facebookGroupId();
        if (group == null || choices.stream().noneMatch(t -> t.id().equals(group)))
            throw conflict("Chọn Group đích trong workspace.");
        var refreshed = sync.syncNow(workspaceId, c);
        if (!"SYNCED".equals(refreshed.status())) throw conflict("Chưa đọc được dữ liệu Sheet mới nhất.");
        var start = OffsetDateTime.now(ZoneOffset.ofHours(7)).plusMinutes(15).withSecond(0).withNano(0);
        var request = new GroupSheetQuickPlanController.Request(r.spreadsheetUrl(), start, null, false, c, group, 5, 10, true);
        var result = confirm ? Objects.requireNonNull(tx.execute(t -> {
            // Same transaction-scoped lock as QuickPlan.confirm: serialize concurrent planning for this Group.
            db.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?),hashtext(?))",
                    (rs, n) -> rs.getObject(1), workspaceId.toString(), group.toString());
            // Recheck under lock before preview/confirm; do not rely on a browser snapshot.
            var current = status(workspaceId, new Request(r.spreadsheetUrl(), group, false, false));
            if (Set.of("QUEUED", "RUNNING").contains(current.state()))
                throw conflict("Đang chạy tự động; không tạo lịch thủ công.");
            long unfinished = current.counts().stream()
                    .filter(x -> !Set.of("PUBLISHED", "FAILED", "CANCELLED").contains(x.status()))
                    .mapToLong(TaskCount::total).sum();
            if (unfinished > 0)
                throw conflict("Đợt Group hiện tại còn " + unfinished + " task chưa kết thúc. Không tạo thêm task.");
            var preview = planner.preview(workspaceId, request);
            if (preview.readyToCreate() == 0) return preview;
            var done = planner.confirm(workspaceId, new GroupSheetQuickPlanController.Request(r.spreadsheetUrl(), start, preview.previewToken(), true, c, group, 5, 10, true));
            if (done.created() != preview.readyToCreate() || done.created() > 100)
                throw conflict("Số task tạo không khớp preview; rollback.");
            if (Boolean.TRUE.equals(r.enableWriteback()))
                writeback.save(workspaceId, new GroupWritebackTargetService.Selection(c, group, true));
            return done;
        })) : planner.preview(workspaceId, request);
        Map<String, Long> reasons = new LinkedHashMap<>();
        int deferred = 0;
        OffsetDateTime first = null, last = null;
        for (var row : result.rows()) {
            if ("BLOCKED".equals(row.action())) reasons.merge(row.reason(), 1L, Long::sum);
            if ("DEFERRED".equals(row.action())) deferred++;
            if ("READY_TO_CREATE".equals(row.action()) && row.scheduledAt() != null) {
                if (first == null || row.scheduledAt().isBefore(first)) first = row.scheduledAt();
                if (last == null || row.scheduledAt().isAfter(last)) last = row.scheduledAt();
            }
        }
        boolean bound = writeback.get(workspaceId, c).enabled();
        return new Result(result.created() > 0 ? "PLANNED_PENDING_APPROVAL" : confirm ? "NO_NEW_TASKS" : "PREVIEW_ONLY",
                result.created() > 0 ? "Đã tạo task PENDING. Chưa duyệt task, chưa bật publisher và chưa đăng." : confirm ? "Không có task mới đủ điều kiện. Xem lý do và số task đã tồn tại." : "Chỉ xem trước lịch; chưa tạo task và chưa đăng.",
                result.groupName(), result.sourceRows(), result.readyToCreate(), result.existing(), result.blocked() - deferred, false, reasons, deferred, result.created(), first, last, bound);
    }
}
