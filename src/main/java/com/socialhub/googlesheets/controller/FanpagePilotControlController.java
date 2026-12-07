package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.publishingjob.bulk.service.FacebookBulkPilotRules;
import com.socialhub.publishingjob.bulk.service.FanpagePilotGate;
import com.socialhub.publishingjob.bulk.service.FanpageSheetRunScope;
import com.socialhub.publishingjob.bulk.service.FacebookBulkRunService;
import com.socialhub.security.AccessService;
import com.socialhub.googlesheets.service.ConfirmedLinkSyncService;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.googlesheets.service.FanpageSheetConnectionService;
import org.springframework.beans.factory.ObjectProvider;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;

import java.time.*;

import com.socialhub.excelimport.service.implement.ExcelAutoPublishService;
import com.socialhub.excelimport.service.implement.ExcelAutoPublishService.BatchPlanRequest;
import com.socialhub.excelimport.service.implement.ExcelAutoPublishService.BatchPlanResult;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import java.util.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/fanpage/pilot-control")
public class FanpagePilotControlController {
    @org.springframework.beans.factory.annotation.Value("${app.facebook.sheet-run.source-target:}")
    private String sourceTarget;
    private final JdbcTemplate db;
    private final AccessService access;
    private final UUID pilot;
    private final boolean configured;
    private final boolean dynamic;
    private final String scopeWorkspace;
    private final String scopePage;
    private final FanpageSheetAuditController audit;
    private final FacebookBulkRunService bulkRuns;
    private final ObjectProvider<ConfirmedLinkSyncService> syncProvider;
    private final GoogleSheetsPreviewService sheets;
    private final FanpageSheetConnectionService sheetConnection;
    private final FanpageFreshTestImport freshImport;
    private final FanpageMultiMediaRunService multiMedia;
    @PersistenceContext
    private EntityManager entityManager;
    private final ExcelAutoPublishService planner;
    private final boolean testAllocation;
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");

    public FanpagePilotControlController(JdbcTemplate db, AccessService access,
                                         ObjectProvider<ConfirmedLinkSyncService> syncProvider, GoogleSheetsPreviewService sheets,
                                         FanpageSheetAuditController audit, FacebookBulkRunService bulkRuns,
                                         ExcelAutoPublishService planner, FanpageSheetConnectionService sheetConnection, FanpageFreshTestImport freshImport, FanpageMultiMediaRunService multiMedia,
                                         @Value("${app.facebook.sheet-run.test-allocation-enabled:false}") boolean testAllocation,
                                         @Value("${app.facebook.sheet-run.enabled:false}") boolean dynamic,
                                         @Value("${app.facebook.sheet-run.workspace-id:}") String scopeWorkspace,
                                         @Value("${FACEBOOK_LIVE_ALLOWED_PAGE_ID:}") String scopePage,
                                         @Value("${app.facebook.bulk-av-enabled:false}") boolean av,
                                         @Value("${app.account-vault.bulk-live-start-enabled:false}") boolean liveStart,
                                         @Value("${app.facebook.bulk-enabled:false}") boolean schedulerBulk,
                                         @Value("${app.facebook.publishing-mode:MOCK}") String schedulerMode,
                                         @Value("${app.facebook.bulk-pilot-run-id:}") String run,
                                         @Value("${app.publisher-enabled:false}") boolean worker,
                                         @Value("${app.automation.live.enabled:false}") boolean other,
                                         @Value("${FACEBOOK_BULK_ENABLED:false}") boolean bulk,
                                         @Value("${FACEBOOK_PUBLISHING_MODE:MOCK}") String mode,
                                         @Value("${META_BASE_URL:http://127.0.0.1:9090}") String base) {
        this.db = db;
        this.access = access;
        this.syncProvider = syncProvider;
        this.sheets = sheets;
        this.pilot = FacebookBulkPilotRules.runId(run);
        this.audit = audit;
        this.bulkRuns = bulkRuns;
        this.dynamic = dynamic;
        this.planner = planner;
        this.testAllocation = testAllocation;
        this.sheetConnection = sheetConnection;
        this.freshImport = freshImport;
        this.multiMedia = multiMedia;
        this.scopeWorkspace = scopeWorkspace;
        this.scopePage = scopePage;
        this.configured = (dynamic ? pilot == null && !av && liveStart && schedulerBulk && "LIVE".equalsIgnoreCase(schedulerMode) : pilot != null) && worker && !other && bulk && "LIVE".equalsIgnoreCase(mode) && "https://graph.facebook.com".equals(base);
    }

    public record Request(String spreadsheetUrl) {
    }

    public record Status(boolean enabled, boolean canResume, boolean canPause, String state, long processing,
                         long futurePending) {
    }

    private UUID connection(UUID w, Request request, boolean create) {
        access.admin(w);
        if (request == null || request.spreadsheetUrl() == null || request.spreadsheetUrl().length() > 2048)
            throw bad();
        String u = request.spreadsheetUrl().trim();
        var m = URL.matcher(u);
        var g = GID.matcher(u);
        if (!m.matches() || !g.find()) throw bad();
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw bad();
        var rows = db.query("SELECT id FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=? AND NOT threads_isolated",
                (r, n) -> r.getObject(1, UUID.class), w, m.group(1), gid);
        if (rows.size() > 1) throw blocked("Có nhiều kết nối trùng tab; cần đối soát.");
        if (rows.isEmpty()) return create ? sheetConnection.connect(w, m.group(1), gid) : null;
        return rows.getFirst();
    }

    private ApiException blocked(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    private ApiException bad() {
        return new ApiException(HttpStatus.BAD_REQUEST, "Dán link Google Sheets hợp lệ có gid của tab.");
    }

    private boolean belongs(UUID w, UUID run) {
        return run != null && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM facebook_bulk_runs WHERE id=? AND workspace_id=?)", Boolean.class, run, w));
    }

    private boolean enabled(UUID w, UUID c, UUID run) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM fanpage_pilot_control WHERE run_id=? AND workspace_id=? AND connection_id=? AND enabled)", Boolean.class, run, w, c));
    }

    private long count(UUID run, String condition) {
        Long n = db.queryForObject("SELECT COUNT(*) FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id WHERE b.bulk_run_id=? AND " + condition, Long.class, run);
        return n == null ? 0 : n;
    }

    private FanpageSheetRunScope.Scope scope(UUID w, UUID c) {
        return FanpageSheetRunScope.forConnection(db, scopeWorkspace, scopePage, w, c);
    }

    private boolean inWorkspace(UUID w, UUID c) {
        var s = scope(w, c);
        return s != null && s.workspace().equals(w);
    }

    private UUID selected(UUID w, UUID c) {
        if (!dynamic) return pilot;
        var rows = db.query("""
                SELECT g.run_id FROM fanpage_pilot_control g JOIN facebook_bulk_runs br ON br.id=g.run_id
                WHERE g.workspace_id=? AND g.connection_id=? AND (g.enabled OR (br.status='RUNNING' AND EXISTS(
                    SELECT 1 FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                    WHERE b.bulk_run_id=g.run_id AND j.status NOT IN ('PUBLISHED','CANCELLED'))))
                ORDER BY g.run_id LIMIT 2
                """, (r, n) -> r.getObject(1, UUID.class), w, c);
        if (rows.size() > 1) throw blocked("Có nhiều đợt chưa kết thúc; admin cần đối soát.");
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Status read(UUID w, UUID c, UUID run) {
        if (!belongs(w, run)) {
            boolean ready = dynamic && configured && inWorkspace(w, c) && !FanpageSheetRunScope.conflicts(db, w, c, null, scope(w, c));
            return new Status(false, ready, false, ready ? "READY_TO_CHECK_SHEET" : dynamic ? "WORKER_OR_SCOPE_DISABLED" : "NO_CONFIGURED_RUN", 0, 0);
        }
        boolean on = enabled(w, c, run);
        boolean linked = FanpagePilotGate.linked(db, run, w, c);
        boolean scoped = !dynamic || (inWorkspace(w, c) && FanpageSheetRunScope.runInScope(db, scope(w, c), run) && !FanpageSheetRunScope.conflicts(db, w, c, run, scope(w, c)));
        if (!on && !linked) return new Status(false, false, false, "SHEET_NOT_LINKED_TO_RUN", 0, 0);
        long processing = count(run, "j.status='PROCESSING'");
        long future = count(run, "j.status='PENDING' AND j.scheduled_at>NOW()");
        boolean clear = FanpagePilotGate.clear(db, run);
        boolean can = configured && scoped && linked && clear && future > 0 && count(run, "j.status='PENDING' AND j.scheduled_at<=NOW()") == 0;
        boolean complete = dynamic && count(run, "j.status NOT IN ('PUBLISHED','CANCELLED')") == 0;
        String state = !configured || !scoped ? "WORKER_OR_SCOPE_DISABLED" : !linked ? "LINK_CHANGED" : processing > 0 ? "PROCESSING" : complete ? "COMPLETED" : !clear ? "REVIEW_OR_NOT_RUNNING" : on ? "ENABLED" : can ? "PAUSED" : "NO_FUTURE_PLAN";
        return new Status(on, can && !on, on, state, processing, future);
    }

    @PostMapping("/status")
    public Status status(@PathVariable UUID workspaceId, @RequestBody Request request) {
        UUID c = connection(workspaceId, request, false);
        if (c == null) return new Status(false, true, false, "Chưa kết nối tab; bấm Bắt đầu để kết nối", 0, 0);
        return read(workspaceId, c, selected(workspaceId, c));
    }

    void requireAutoStartConfigured() {
        if (!dynamic || !configured) throw blocked("Worker Sheet LIVE chưa được cấu hình đúng.");
    }

    public record PrepareJobsRequest(String spreadsheetUrl, LocalDate startDate, LocalTime startTime,
                                     Integer maxRows, Boolean confirmSchedule,
                                     Map<UUID, String> previewTokens) {
    }

    public record ImportPlan(UUID importId, BatchPlanResult result, String error) {
    }

    public record PrepareJobsResult(UUID connectionId, LocalDate startDate, LocalTime startTime,
                                    int intervalMinutes, int maxPostsPerDay, int maxRows,
                                    boolean confirmed, int createdJobs, List<ImportPlan> imports) {
    }

    public record SchedulePolicyRequest(String spreadsheetUrl, Integer intervalMinutes, Integer maxPostsPerDay) {}

    @PostMapping("/schedule-policy/read")
    public FanpageSchedulePolicy schedulePolicy(@PathVariable UUID workspaceId, @RequestBody Request request) {
        UUID c = connection(workspaceId, request, false);
        if (c == null) throw blocked("Tab chưa kết nối.");
        return FanpageSchedulePolicy.read(db, workspaceId, c);
    }

    @PostMapping("/schedule-policy")
    @Transactional
    public FanpageSchedulePolicy updateSchedulePolicy(@PathVariable UUID workspaceId,
                                                       @RequestBody SchedulePolicyRequest request) {
        if (request == null || request.intervalMinutes() == null || request.maxPostsPerDay() == null)
            throw bad();
        UUID c = connection(workspaceId, new Request(request.spreadsheetUrl()), false);
        if (c == null) throw blocked("Tab chưa kết nối.");
        var policy = new FanpageSchedulePolicy(request.intervalMinutes(), request.maxPostsPerDay());
        policy.validate();
        // Do not race the AutoStart state machine; use the same lock order.
        db.query("SELECT workspace_id FROM fanpage_auto_start WHERE workspace_id=? ORDER BY sheet_url FOR UPDATE",
                (rs,n) -> rs.getObject(1, UUID.class), workspaceId);
        FanpageSheetRunScope.lock(db);
        db.queryForObject("SELECT id FROM google_sheet_connections WHERE workspace_id=? AND id=? FOR UPDATE",
                UUID.class, workspaceId, c);
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM fanpage_auto_start WHERE workspace_id=? AND state IN ('QUEUED','PREPARING','RUNNING'))
                OR EXISTS(SELECT 1 FROM fanpage_pilot_control WHERE workspace_id=? AND connection_id=? AND enabled)
                OR EXISTS(SELECT 1 FROM google_sheet_import_links l JOIN excel_import_rows r ON r.import_id=l.import_id
                    JOIN publishing_jobs j ON j.post_id=r.post_id JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled AND a.platform='FACEBOOK_PAGE'
                      AND j.status NOT IN ('PUBLISHED','CANCELLED'))
                """, Boolean.class, workspaceId, workspaceId, c, workspaceId, c)))
            throw blocked("Chỉ đổi chính sách khi không còn đợt đang chạy hoặc job chưa kết thúc.");
        if (db.update("UPDATE google_sheet_connections SET fanpage_interval_minutes=?, fanpage_max_posts_per_day=? WHERE workspace_id=? AND id=?",
                policy.intervalMinutes(), policy.maxPostsPerDay(), workspaceId, c) != 1)
            throw blocked("Kết nối Sheet đã thay đổi.");
        return policy;
    }

    /**
     * Recover the scheduling step for existing imports on this exact tab.
     * Preview first; confirmation requires the allocator's token for each chosen import.
     * Deliberately not @Transactional: the allocator owns its per-row transactions.
     * This endpoint never starts a bulk run, modifies the Sheet, or imports new rows.
     */
    @PostMapping("/prepare-jobs")
    public PrepareJobsResult prepareJobs(@PathVariable UUID workspaceId,
                                         @RequestBody PrepareJobsRequest request) {
        return prepareJobsForAutoStart(workspaceId, null, request);
    }

    // Internal entry point only. The public endpoint cannot supply a paused-run exception.
    PrepareJobsResult prepareJobsForAutoStart(UUID workspaceId, UUID pausedRun, PrepareJobsRequest request) {
        if (request == null) throw bad();
        UUID c = connection(workspaceId, new Request(request.spreadsheetUrl()), false);
        if (c == null) throw blocked("Tab chưa có kết nối import; không tự import lại.");
        if (!dynamic || !configured) throw blocked("Worker Sheet LIVE chưa được cấu hình đúng.");
        var allowed = scope(workspaceId, c);
        if (allowed == null || !allowed.workspace().equals(workspaceId))
            throw blocked("Chưa xác định được phạm vi Fanpage của tab này.");
        boolean confirm = Boolean.TRUE.equals(request.confirmSchedule());
        if (pausedRun != null && !pausedPlanningAllowed(workspaceId,c,pausedRun))
            throw blocked("Đợt cần bổ sung phải thuộc đúng tab và đang tạm dừng.");
        if (confirm && FanpageSheetRunScope.conflicts(db, workspaceId, c, pausedRun, scope(workspaceId, c)))
            throw blocked("Đang có đợt Fanpage hoạt động; dừng đợt trước khi chuẩn bị lịch mới.");
        Map<UUID, String> tokens = request.previewTokens() == null ? Map.of() : request.previewTokens();
        if (confirm && (tokens.isEmpty() || tokens.values().stream().anyMatch(t -> t == null || t.isBlank())))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cần previewTokens của các import muốn xác nhận.");
        if (confirm && (request.startDate() == null || request.startTime() == null || request.maxRows() == null))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Giữ nguyên startDate, startTime và maxRows từ kết quả preview.");
        int max = request.maxRows() == null ? 100 : request.maxRows();
        if (max < 1 || max > 500)
            throw new ApiException(HttpStatus.BAD_REQUEST, "maxRows phải từ 1 đến 500 cho mỗi import.");
        var policy = FanpageSchedulePolicy.read(db, workspaceId, c);
        int allocationInterval = policy.intervalMinutes(), allocationPerDay = policy.maxPostsPerDay();
        ZoneId vn = ZoneId.of("Asia/Ho_Chi_Minh");
        LocalTime time = request.startTime() == null ? LocalTime.of(9, 0) : request.startTime();
        ZonedDateTime now = ZonedDateTime.now(vn);
        LocalDate date = request.startDate();
        if (date == null) {
            date = now.toLocalDate();
            if (!date.atTime(time).atZone(vn).isAfter(now.plusMinutes(6))) date = date.plusDays(1);
        }
        if (!date.atTime(time).atZone(vn).isAfter(now.plusMinutes(5)))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Giờ bắt đầu phải cách hiện tại hơn 5 phút; xem trước lại.");
        // Fanpage Sheet planner supports a partial first calendar day. Do not delay to tomorrow merely because fewer slots fit tonight.

        record Target(UUID importId, String page) {
        }
        var linked = db.query("""
                SELECT DISTINCT e.id, a.external_account_id
                FROM google_sheet_import_links l
                JOIN google_sheet_connections g ON g.id=l.connection_id AND g.workspace_id=l.workspace_id
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                  AND g.sync_status='SYNCED' AND g.writeback_enabled
                  AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
                ORDER BY e.id
                """, (rs, n) -> new Target(rs.getObject(1, UUID.class), rs.getString(2)), workspaceId, c);
        if (linked.isEmpty()) throw blocked("Không có import Fanpage đã liên kết và đồng bộ đúng tab.");
        var targets = linked.stream().filter(t -> allowed.allows(t.page())).toList();
        if (targets.isEmpty()) throw blocked("Import không thuộc Fanpage được cấp quyền.");
        if (confirm && !targets.stream().map(Target::importId).collect(java.util.stream.Collectors.toSet()).containsAll(tokens.keySet()))
            throw blocked("Có import trong previewTokens không thuộc tab hoặc phạm vi Fanpage này.");
        List<ImportPlan> results = new ArrayList<>();
        int created = 0;
        for (var target : targets) {
            UUID id = target.importId();
            if (confirm && !tokens.containsKey(id)) continue;
            try {
                if (confirm && (!Objects.equals(allowed, scope(workspaceId, c))
                        || (pausedRun != null && !pausedPlanningAllowed(workspaceId,c,pausedRun))
                        || FanpageSheetRunScope.conflicts(db, workspaceId, c, pausedRun, scope(workspaceId, c))))
                    throw blocked("Phạm vi Fanpage hoặc trạng thái đợt đăng đã thay đổi; xem trước lại.");
                var result = planner.planFanpageSheetBatch(workspaceId, id, new BatchPlanRequest(
                        "KEEP_FUTURE_RESCHEDULE_EXPIRED", date, time, allocationInterval, allocationPerDay,
                        vn.getId(), max, !confirm, confirm, confirm ? tokens.get(id) : null));
                created += result.createdJobs();
                results.add(new ImportPlan(id, result, null));
            } catch (ApiException ex) {
                results.add(new ImportPlan(id, null, ex.getMessage()));
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(FanpagePilotControlController.class)
                        .warn("Prepare jobs failed for import {}", id, ex);
                results.add(new ImportPlan(id, null, "Không lập được lịch; xem log backend cho import này."));
            }
        }
        return new PrepareJobsResult(c, date, time, allocationInterval, allocationPerDay, max,
                confirm, created, List.copyOf(results));
    }

    private boolean pausedPlanningAllowed(UUID w, UUID c, UUID run) {
        return Objects.equals(selected(w,c),run) && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM fanpage_pilot_control g JOIN facebook_bulk_runs br ON br.id=g.run_id
                  WHERE g.workspace_id=? AND g.connection_id=? AND g.run_id=? AND br.workspace_id=g.workspace_id
                    AND NOT g.enabled AND br.status='RUNNING'
                    AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                      WHERE b.bulk_run_id=br.id AND j.status NOT IN ('PENDING','PUBLISHED','CANCELLED')))
                """,Boolean.class,w,c,run));
    }

    @PostMapping({"/resume", "/start"})
    @Transactional
    public Status resume(@PathVariable UUID workspaceId, @RequestBody Request request) {
        UUID c = connection(workspaceId, request, true);
        FanpageSheetRunScope.Scope scope = null;
        if (dynamic) {
            if (!configured)
                throw blocked("Worker Sheet LIVE chưa sẵn sàng: kiểm tra chế độ LIVE, bulk, publisher và bulk-live-start; không cần Pilot ID.");
            FanpageSheetRunScope.lock(db);
            scope = scope(workspaceId, c);
            if (scope == null || !scope.workspace().equals(workspaceId))
                throw blocked("Chưa có ánh xạ Fanpage hợp lệ cho tab này. Hãy import Sheet theo Topic trước khi Bắt đầu; không tự chọn ngẫu nhiên.");
        }
        final FanpageSheetRunScope.Scope startScope = scope;
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM google_sheet_import_links WHERE workspace_id=? AND connection_id=? AND enabled)", Boolean.class, workspaceId, c))) {
            if (!dynamic || !testAllocation || !configured || startScope == null || startScope.page() == null || FanpageSheetRunScope.conflicts(db, workspaceId, c, null, scope(workspaceId, c)))
                throw blocked("Chưa có import liên kết; chế độ nghiệm thu một bài chưa sẵn sàng.");
            freshImport.prepare(workspaceId, c, startScope.page(), request.spreadsheetUrl().trim());
        }
        UUID run = selected(workspaceId, c);
        if (dynamic && FanpageSheetRunScope.conflicts(db, workspaceId, c, run, startScope))
            throw blocked("Tab hoặc Fanpage đang thuộc đợt khác; không mở lịch trùng.");
        if (!belongs(workspaceId, run)) {
            if (!dynamic) throw blocked("Không có pilot đã cấu hình cho workspace.");
            var report = audit.preview(workspaceId, new FanpageSheetAuditController.Request(request.spreadsheetUrl()));
            var plan = report.draft();
            if (plan == null && testAllocation && startScope.page() != null && report.total() == 1 && report.counts().getOrDefault("NO_JOB", 0) == 1) {
                prepareApprovedTestRow(workspaceId, c, request.spreadsheetUrl().trim(), startScope);
                // Reuse all existing validation, approval and LIVE run gates after the old allocator.
                plan = audit.preview(workspaceId, new FanpageSheetAuditController.Request(request.spreadsheetUrl())).draft();
                if (plan == null || plan.rows().size() != 1)
                    throw blocked("Lịch thử nghiệm chưa qua kiểm tra; không tạo đợt và không gửi bài.");
            }
            if (plan == null || plan.rows().isEmpty())
                throw blocked("Không có job đủ điều kiện. Kết quả audit: " + report.counts()
                        + ". Nếu NO_JOB, dùng /fanpage/pilot-control/prepare-jobs để lập lịch cho import đã lưu (preview rồi xác nhận). Xem /fanpage/sheet-audit/preview để đối soát; không gửi bài.");
            if (!c.equals(plan.connectionId()) || plan.rows().size() > 10000 || plan.rows().stream().anyMatch(r -> !FanpageSheetRunScope.jobInScope(db, startScope, r.jobId())))
                throw blocked("Đợt không thuộc Fanpage được cấp quyền hoặc có media không hợp lệ.");
            var created = audit.createApprovedDraft(workspaceId, plan);
            run = created.bulkRunId();
            if (!FanpageSheetRunScope.runInScope(db, startScope, run)) throw blocked("Phạm vi Fanpage thay đổi.");
            bulkRuns.startSheet(access.userId(), run, c);
        }
        return enableVerifiedRun(workspaceId,c,request,run,startScope);
    }

    /** Called only inside the existing auto-start task transaction. */
    UUID activateMultiMedia(UUID workspaceId,Request request,UUID connection,List<UUID> ids) {
        requireAutoStartConfigured();
        if(!multiMedia.enabled()||!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw blocked("Multi-media Start is disabled");
        if(!connection.equals(connection(workspaceId,request,false)))throw blocked("Sheet connection changed");
        FanpageSheetRunScope.lock(db);
        var scope=scope(workspaceId,connection);
        if(scope==null||!scope.workspace().equals(workspaceId)||selected(workspaceId,connection)!=null||FanpageSheetRunScope.conflicts(db,workspaceId,connection,null,scope))throw blocked("Page or Sheet already has an active run");
        if(ids.isEmpty()||ids.size()>10000||ids.stream().anyMatch(id->!FanpageSheetRunScope.jobInScope(db,scope,id)))throw blocked("Multi-media jobs are outside the approved scope");
        var created=bulkRuns.createSheet(access.userId(),new com.socialhub.publishingjob.bulk.dto.CreateFacebookBulkRunRequest(workspaceId,ids),connection);
        UUID run=created.bulkRunId();
        if(!multiMedia.isMultiRun(run)||!FanpageSheetRunScope.runInScope(db,scope,run))throw blocked("Multi-media run scope changed");
        bulkRuns.startSheet(access.userId(),run,connection);
        if(!enableVerifiedRun(workspaceId,connection,request,run,scope).enabled())throw blocked("Multi-media run was not enabled");
        return run;
    }

    private Status enableVerifiedRun(UUID workspaceId,UUID c,Request request,UUID run,FanpageSheetRunScope.Scope startScope) {
        db.queryForObject("SELECT id FROM facebook_bulk_runs WHERE id=? FOR UPDATE", UUID.class, run);
        Status before = read(workspaceId, c, run);
        if (before.enabled()) return before;
        if (!before.canResume())
            throw blocked("Chưa có đợt đã duyệt với lịch tương lai hoặc worker chưa được cấu hình.");
        validateSheet(workspaceId, c, request.spreadsheetUrl().trim(), run);
        if (!read(workspaceId, c, run).canResume())
            throw blocked("Đợt đã thay đổi hoặc lịch đã đến hạn; không bắt đầu.");
        ConfirmedLinkSyncService sync = syncProvider.getIfAvailable();
        if (sync == null) throw blocked("Worker đồng bộ permalink chưa khả dụng.");
        db.query("SELECT connection_id FROM confirmed_link_sync WHERE workspace_id=? AND connection_id=? FOR UPDATE",
                (rs, i) -> rs.getObject(1, UUID.class), workspaceId, c);
        var syncStatus = sync.status(workspaceId, c);
        if (!syncStatus.canStart() || (!syncStatus.enabled() && !Set.of("NOT_RUN", "PAUSED").contains(syncStatus.lastState())))
            throw blocked("Đồng bộ permalink chưa được cấp quyền hoặc cần đối soát lỗi trước khi bắt đầu.");
        if (!syncStatus.enabled()) sync.set(workspaceId, c, true);
        if (dynamic && !Objects.equals(startScope, scope(workspaceId, c)))
            throw blocked("Fanpage kết nối đã thay đổi; không bắt đầu.");
        int n = db.update("""
                INSERT INTO fanpage_pilot_control(run_id,connection_id,workspace_id,enabled) VALUES (?,?,?,TRUE)
                ON CONFLICT(run_id) DO UPDATE SET enabled=TRUE,updated_at=NOW()
                WHERE fanpage_pilot_control.workspace_id=EXCLUDED.workspace_id AND fanpage_pilot_control.connection_id=EXCLUDED.connection_id
                """, run, c, workspaceId);
        if (n != 1) throw blocked("Đợt đã liên kết tab khác.");
        return read(workspaceId, c, run);
    }

    /**
     * Opt-in acceptance test only: one new, already approved row on the authorized Page.
     * No import, re-approval, reset, or rescheduling of an existing job is performed here.
     * Runs inside resume's transaction, under its advisory lock and LIVE scope checks.
     */
    private void prepareApprovedTestRow(UUID w, UUID c, String url, FanpageSheetRunScope.Scope scope) {
        if (!dynamic || !configured || scope == null || !scope.workspace().equals(w))
            throw blocked("Phạm vi thử nghiệm chưa được cấp quyền.");
        var imported = db.query("""
                SELECT e.id,p.id,p.content,r.source_publish_date,e.publish_time,g.tab_name
                FROM google_sheet_import_links l
                JOIN google_sheet_connections g ON g.id=l.connection_id AND g.workspace_id=l.workspace_id
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN excel_import_rows r ON r.import_id=e.id
                JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id
                WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled
                  AND g.sync_status='SYNCED' AND g.writeback_enabled
                  AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND a.external_account_id=?
                  AND e.imported_rows=1 AND r.source_row_number=2 AND r.processing_status='IMPORTED'
                  AND EXISTS (SELECT 1 FROM google_sheet_resolved_rows m WHERE m.connection_id=l.connection_id
                    AND m.workspace_id=l.workspace_id AND m.import_id=r.import_id AND m.excel_row_id=r.id AND m.sheet_row_number=2)
                  AND r.source_status='Chưa đăng' AND COALESCE(BTRIM(r.source_published_url),'')=''
                  AND p.approval_status='APPROVED' AND p.status IN ('DRAFT','READY') AND p.scheduled_at IS NULL
                  AND r.source_publish_date IS NOT NULL AND e.publish_time IS NOT NULL
                  AND (SELECT COUNT(*) FROM excel_import_rows x WHERE x.import_id=e.id)=1
                  AND (SELECT COUNT(*) FROM google_sheet_import_links x WHERE x.connection_id=g.id AND x.enabled)=1
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM posts x WHERE x.workspace_id=p.workspace_id AND x.id<>p.id AND x.content=p.content)
                FOR UPDATE OF l,g,e,r,p,a
                """, (rs, n) -> new FanpageTestAllocation.Source(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getObject(4, LocalDate.class), rs.getObject(5, LocalTime.class), rs.getString(6)), c, w, scope.page());
        if (imported.size() != 1)
            throw blocked("Cần một dòng thử nghiệm mới, đã import, đã duyệt và liên kết đúng Fanpage. Không dùng lại dữ liệu đã đăng.");
        var source = imported.getFirst();
        if (source.tab() == null || source.tab().isBlank() || source.tab().length() > 80 || source.tab().contains("'") || source.tab().contains("\n") || source.tab().contains("\r"))
            throw bad();
        var media = db.query("SELECT media_type,source_url,public_url FROM post_media WHERE post_id=? ORDER BY display_order,id FOR UPDATE",
                (rs, n) -> new FanpageTestAllocation.Media(rs.getString(1), rs.getString(2), rs.getString(3)), source.postId());
        var page = sheets.preview(w, new GoogleSheetsDto.PreviewRequest(url, "'" + source.tab() + "'!A1:L3"));
        if (!FanpageTestAllocation.matches(source, page.rows(), media))
            throw blocked("Dòng thử nghiệm không khớp nguồn, trạng thái, ngày hoặc media. Không gửi bài.");
        var policy = FanpageSchedulePolicy.read(db, w, c);
        var request = FanpageTestAllocation.request(source.publishTime(), policy.intervalMinutes(), policy.maxPostsPerDay(), Instant.now(), true, null);
        var preview = planner.planFanpageSheetBatch(w, source.importId(), request);
        if (!FanpageTestAllocation.eligible(source, preview))
            throw blocked("Bộ phân bổ lịch không tìm được lịch hợp lệ hoặc bài cần duyệt lại.");
        var result = planner.planFanpageSheetBatch(w, source.importId(), FanpageTestAllocation.confirm(request, preview.previewToken()));
        if (result.createdJobs() != 1 || result.blocked() != 0 || result.alreadyPlanned() != 0)
            throw blocked("Không tạo được đúng một job mới; giao dịch không được tiếp tục.");
        entityManager.flush(); // JDBC audit below must see the allocation marker before commit.
    }

    private record Planned(UUID id, int row, String content, OffsetDateTime scheduled, UUID accountId) {
    }

    private void validateSheet(UUID workspace, UUID connection, String url, UUID run) {
        if(multiMedia.isMultiRun(run)) {multiMedia.validateRun(workspace,connection,url,run);return;}
        String tab = db.queryForObject("SELECT tab_name FROM google_sheet_connections WHERE id=? AND workspace_id=?", String.class, connection, workspace);
        if (tab == null || tab.isBlank() || tab.length() > 80 || tab.contains("'") || tab.contains("\n") || tab.contains("\r"))
            throw bad();
        // Lock existing approved job/post rows while validating. No jobs or dates are created/changed.
        var jobs = db.query("""
                SELECT j.id,m.sheet_row_number,p.content,j.scheduled_at,a.id
                FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                JOIN posts p ON p.id=j.post_id JOIN social_accounts a ON a.id=j.social_account_id
                JOIN excel_import_rows r ON r.post_id=p.id
                JOIN google_sheet_import_links l ON l.import_id=r.import_id AND l.workspace_id=p.workspace_id
                JOIN excel_imports e ON e.id=r.import_id AND e.workspace_id=l.workspace_id AND e.social_account_id=a.id
                JOIN google_sheet_resolved_rows m ON m.connection_id=l.connection_id AND m.workspace_id=l.workspace_id AND m.import_id=r.import_id AND m.excel_row_id=r.id
                WHERE b.bulk_run_id=? AND p.workspace_id=? AND a.workspace_id=p.workspace_id
                  AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND p.approval_status='APPROVED'
                  AND p.status IN ('READY','SCHEDULED') AND j.status='PENDING' AND j.attempt_count=0
                  AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
                  AND j.scheduled_at>NOW() AND l.connection_id=? AND l.enabled
                  AND (r.processing_status IS NULL OR r.processing_status NOT LIKE 'SKIPPED_%')
                ORDER BY j.id,m.sheet_row_number FOR UPDATE OF j,p
                """, (rs, i) -> new Planned(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class), rs.getObject(5, UUID.class)), run, workspace, connection);
        if (jobs.isEmpty() || jobs.size() > 10000 || jobs.size() != count(run, "j.status='PENDING'") || jobs.stream().map(Planned::id).distinct().count() != jobs.size()
                || jobs.stream().map(Planned::row).distinct().count() != jobs.size())
            throw blocked("Đợt có job chưa đủ điều kiện hoặc ánh xạ trùng.");
        // Read only the 200-row blocks which contain a pending run job, plus the header block.
        Map<Integer, List<String>> cells = new HashMap<>();
        var blocks = new TreeSet<Integer>();
        blocks.add(1);
        for (var job : jobs) {
            if (job.row() < 2 || job.row() > 10001) throw blocked("Dòng nguồn không hợp lệ.");
            blocks.add(1 + ((job.row() - 1) / 200) * 200);
        }
        final long started = System.nanoTime();
        for (int first : blocks) {
            if (System.nanoTime() - started > java.util.concurrent.TimeUnit.SECONDS.toNanos(90))
                throw blocked("Đọc Sheet quá thời gian kiểm tra; chưa bắt đầu.");
            var page = sheets.preview(workspace, new GoogleSheetsDto.PreviewRequest(url, "'" + tab + "'!A" + first + ":M" + (first + 199)));
            for (var row : page.rows())
                if (cells.putIfAbsent(row.rowNumber(), row.cells()) != null) throw blocked("Dòng Sheet trùng.");
        }
        if (!FanpageStartCheck.header(cells.get(1))) throw blocked("Mẫu cột B/F/I không khớp.");
        var pages = db.query("SELECT id,display_name FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE' AND status='CONNECTED'",
                (rs, i) -> new FanpageSheetBatchRows.Page(rs.getObject(1, UUID.class), rs.getString(2)), workspace);
        for (var job : jobs) {
            var sourceRow = cells.get(job.row());
            if (!com.socialhub.googlesheets.service.SheetPlatformStatus.fanpageEligible(FanpageSheetBatchRows.cell(sourceRow,6), FanpageSheetBatchRows.cell(sourceRow,7), FanpageSheetBatchRows.cell(sourceRow,8), FanpageSheetBatchRows.cell(sourceRow,11)))
                throw blocked("Dòng đã có link Facebook hoặc trạng thái không rõ; cần đối soát.");
            var typedRefs=db.query("SELECT source_url,public_url,media_type FROM post_media WHERE post_id=(SELECT post_id FROM publishing_jobs WHERE id=?) ORDER BY display_order,id",
                (rs,i)->new String[]{rs.getString(1),rs.getString(2),rs.getString(3)},job.id());
            if (!FanpageSheetBatchRows.matchesMedia(cells.get(1), sourceRow, typedRefs)) throw blocked("Loại media không khớp tại dòng "+job.row());
            var targets = FanpageSheetBatchRows.matchingPages(pages,FanpageSheetBatchRows.cell(sourceRow,2),
                    FanpageSheetBatchRows.configuredTarget(sourceTarget,workspace,connection));
            if (targets.size() != 1 || !targets.getFirst().id().equals(job.accountId()))
                throw blocked("Topic hoặc trạng thái G không khớp tại dòng " + job.row() + "; không bắt đầu.");
            var refs = db.query("SELECT source_url,public_url FROM post_media WHERE post_id=(SELECT post_id FROM publishing_jobs WHERE id=?) ORDER BY display_order,id",
                    (rs, i) -> new FanpageStartCheck.Media(rs.getString(1), rs.getString(2)), job.id());
            var source = cells.get(job.row());
            String date = source != null && source.size() > 5 && source.get(5) != null ? source.get(5).trim() : "";
            boolean allocated = !FanpageStartCheck.dateMatches(date, job.scheduled()) && audit.verifiedAllocation(
                    connection, workspace, job.row(), job.id(), date, job.scheduled().toInstant(), Instant.now());
            boolean av=typedRefs.size()==1 && Set.of("VIDEO","REEL").contains(Objects.toString(typedRefs.getFirst()[2],""));
            // AV uses the same explicit provenance and link checks above, plus the exact media type and public video URL.
            boolean valid=av ? source!=null && Objects.equals(FanpageSheetBatchRows.cell(source,1),job.content())
                    && (allocated || FanpageStartCheck.dateMatches(date,job.scheduled()))
                    && FanpageSheetBatchRows.publicVideo(typedRefs.getFirst()[1])
                    : FanpageStartCheck.matches(source, job.content(), job.scheduled(), refs, allocated);
            if (!valid) throw blocked("Nội dung, media, link hoặc lịch F không khớp tại dòng " + job.row() + "; không bắt đầu.");
        }
    }

    @PostMapping("/pause")
    @Transactional
    public Status pause(@PathVariable UUID workspaceId, @RequestBody Request request) {
        UUID c = connection(workspaceId, request, false);
        if (c == null) return new Status(false, true, false, "Chưa kết nối tab; bấm Bắt đầu để kết nối", 0, 0);
        if (dynamic) FanpageSheetRunScope.lock(db);
        UUID run = selected(workspaceId, c);
        if (!belongs(workspaceId, run)) return read(workspaceId, c, run);
        db.queryForObject("SELECT id FROM facebook_bulk_runs WHERE id=? FOR UPDATE", UUID.class, run);
        db.update("UPDATE fanpage_pilot_control SET enabled=FALSE,updated_at=NOW() WHERE run_id=? AND workspace_id=? AND connection_id=?", run, workspaceId, c);
        return read(workspaceId, c, run);
    }
}
