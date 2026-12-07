package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.implement.ExcelAutoPublishService;
import com.socialhub.excelimport.service.implement.ExcelThreadsBridgeService;
import com.socialhub.grouppublishingtask.excel.GroupSheetQuickPlanController;
import com.socialhub.grouppublishingtask.excel.GroupWritebackTargetService;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

/**
 * Sheet import and platform-specific confirmation; no direct provider calls or bypass of existing gates.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/social-sheet")
public class SocialSheetWorkflowController {
    private final AccessService access;
    private final JdbcTemplate db;
    private final FanpageSheetBatchPreparationController importer;
    private final ExcelAutoPublishService fanpage;
    private final FanpagePilotControlController runs;
    private final FanpageAutoStartService autoStart;
    private final GroupSheetQuickPlanController groups;
    private final GroupWritebackTargetService groupLinks;
    private final ExcelThreadsBridgeService threads;

    public SocialSheetWorkflowController(AccessService access, JdbcTemplate db,
                                         FanpageSheetBatchPreparationController importer, ExcelAutoPublishService fanpage,
                                         FanpagePilotControlController runs, GroupSheetQuickPlanController groups,
                                         GroupWritebackTargetService groupLinks, ExcelThreadsBridgeService threads, FanpageAutoStartService autoStart) {
        this.access = access;
        this.db = db;
        this.importer = importer;
        this.fanpage = fanpage;
        this.autoStart = autoStart;
        this.runs = runs;
        this.groups = groups;
        this.groupLinks = groupLinks;
        this.threads = threads;
    }

    public record ImportRequest(String spreadsheetUrl, LocalTime publishTime, boolean confirmImport) {
    }

    public record ImportResult(FanpageSheetBatchPreparationController.Result preparation, List<UUID> linkedImportIds) {
    }

    public record FanpagePlanRequest(UUID connectionId, UUID importId, LocalDate startDate, LocalTime startTime,
                                     Integer intervalMinutes, Integer maxPostsPerDay, Integer maxRows,
                                     boolean confirmSchedule, String previewToken) {
    }

    public record GroupPlanRequest(UUID connectionId, UUID facebookGroupId, String spreadsheetUrl,
                                   OffsetDateTime startAt,
                                   Integer intervalMinutes, Integer maxTasksPerDay, boolean confirmSchedule,
                                   String previewToken) {
    }

    public record ThreadsPlanRequest(UUID connectionId, UUID threadsAccountId, LocalDate startDate, LocalTime startTime,
                                     Integer intervalMinutes, Integer maxPer24Hours, boolean confirmSchedule,
                                     String previewToken) {
    }

    public record StartRequest(String spreadsheetUrl, boolean confirmStart, List<UUID> expectedPageAccountIds) {
        public StartRequest(String spreadsheetUrl,boolean confirmStart) {this(spreadsheetUrl,confirmStart,null);}
    }

    private static ApiException bad(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, message);
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    private List<UUID> linked(UUID w, UUID c) {
        if (c == null) throw bad("Thiếu connectionId");
        return db.query("""
                SELECT DISTINCT e.id FROM google_sheet_import_links l
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN google_sheet_connections g ON g.id=l.connection_id AND g.workspace_id=l.workspace_id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled AND g.writeback_enabled
                  AND g.sync_status='SYNCED' ORDER BY e.id
                """, (r, n) -> r.getObject(1, UUID.class), w, c);
    }

    @PostMapping("/import")
    public ImportResult importSheet(@PathVariable UUID workspaceId, @RequestBody ImportRequest r) {
        access.admin(workspaceId);
        if (r == null || (r.confirmImport() && r.publishTime() == null))
            throw bad("Cần link Sheet và giờ đăng khi xác nhận import");
        var result = importer.prepare(workspaceId, new FanpageSheetBatchPreparationController.Request(
                r.spreadsheetUrl(), null, r.publishTime(), null, null, r.confirmImport()));
        return new ImportResult(result, linked(workspaceId, result.connectionId()));
    }

    @PostMapping("/fanpage/plan")
    public ExcelAutoPublishService.BatchPlanResult fanpagePlan(@PathVariable UUID workspaceId, @RequestBody FanpagePlanRequest r) {
        access.admin(workspaceId);
        if (r == null || r.importId() == null || !linked(workspaceId, r.connectionId()).contains(r.importId()))
            throw conflict("Import chưa liên kết đúng tab");
        return fanpage.planBatch(workspaceId, r.importId(), new ExcelAutoPublishService.BatchPlanRequest(
                "KEEP_FUTURE_RESCHEDULE_EXPIRED", r.startDate(), r.startTime(), r.intervalMinutes(), r.maxPostsPerDay(),
                "Asia/Ho_Chi_Minh", r.maxRows(), !r.confirmSchedule(), r.confirmSchedule(), r.previewToken()));
    }

    @PostMapping("/fanpage/start")
    public FanpageAutoStartService.Status fanpageStart(@PathVariable UUID workspaceId, @RequestBody StartRequest r) {
        access.admin(workspaceId);
        if (r == null || !r.confirmStart()) throw bad("confirmStart=true bắt buộc");
        return autoStart.start(workspaceId, r.spreadsheetUrl(),r.expectedPageAccountIds());
    }

    @PostMapping("/fanpage/auto-status")
    public FanpageAutoStartService.Status fanpageStatus(@PathVariable UUID workspaceId, @RequestBody StartRequest r) {
        return autoStart.status(workspaceId, r == null ? null : r.spreadsheetUrl());
    }

    @PostMapping("/fanpage/auto-pause")
    public FanpageAutoStartService.Status fanpagePause(@PathVariable UUID workspaceId, @RequestBody StartRequest r) {
        return autoStart.pause(workspaceId, r == null ? null : r.spreadsheetUrl());
    }

    @PostMapping("/group/plan")
    public GroupSheetQuickPlanController.Result groupPlan(@PathVariable UUID workspaceId, @RequestBody GroupPlanRequest r) {
        access.admin(workspaceId);
        if (r == null || r.facebookGroupId() == null || linked(workspaceId, r.connectionId()).isEmpty())
            throw conflict("Cần Group ID và tab đã import");
        var request = new GroupSheetQuickPlanController.Request(r.spreadsheetUrl(), r.startAt(), r.previewToken(),
                r.confirmSchedule(), r.connectionId(), r.facebookGroupId(), r.intervalMinutes(), r.maxTasksPerDay());
        return r.confirmSchedule() ? groups.confirm(workspaceId, request) : groups.preview(workspaceId, request);
    }

    @PostMapping("/group/writeback-target")
    public GroupWritebackTargetService.Target groupWriteback(@PathVariable UUID workspaceId,
                                                             @RequestBody GroupWritebackTargetService.Selection r) {
        access.admin(workspaceId);
        return groupLinks.save(workspaceId, r);
    }

    @PostMapping("/threads/plan")
    public ExcelThreadsBridgeService.MultiResult threadsPlan(@PathVariable UUID workspaceId, @RequestBody ThreadsPlanRequest r) {
        access.admin(workspaceId);
        if (r == null || r.threadsAccountId() == null) throw bad("Cần Threads account ID");
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections c JOIN google_sheet_connections isolated
                   ON isolated.workspace_id=c.workspace_id AND isolated.spreadsheet_id=c.spreadsheet_id
                    AND isolated.tab_gid=c.tab_gid AND isolated.threads_isolated
                   WHERE c.id=? AND c.workspace_id=?)
                """,Boolean.class,r.connectionId(),workspaceId)))
            throw conflict("Use Multi Threads with the independent connection for this shared source");
        var ids = linked(workspaceId, r.connectionId());
        if (ids.isEmpty()) throw conflict("Tab chưa có import liên kết");
        return threads.planAll(workspaceId, new ExcelThreadsBridgeService.MultiRequest(ids, r.threadsAccountId(),
                r.startDate(), r.startTime(), r.intervalMinutes(), r.maxPer24Hours(), !r.confirmSchedule(), r.confirmSchedule(), r.previewToken()));
    }
}
