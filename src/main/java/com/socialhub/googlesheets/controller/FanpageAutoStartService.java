package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.implement.ExcelAutoPublishService.BatchPlanResult;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.security.AccessService;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Durable, explicitly authorized workflow; actual dispatch remains with the existing Fanpage worker.
 */
@Service
public class FanpageAutoStartService {
    private static final int LIMIT = 10000;
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private final AccessService access;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FanpageSheetBatchPreparationController importer;
    private final FanpagePilotControlController runs;
    private final FanpageSheetAuditController audit;
    private final GoogleSheetsPreviewService sheets;
    private final FanpagePendingJobRecoveryService recovery;
    private final FanpageMultiMediaRunService multiMedia;
    private final String role;
    private final LocalTime publishTime;
    private final boolean plannerEnabled;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean working = new AtomicBoolean();

    public FanpageAutoStartService(AccessService access, JdbcTemplate db, PlatformTransactionManager manager,
                                   FanpageSheetBatchPreparationController importer, FanpagePilotControlController runs,
                                   FanpageSheetAuditController audit, GoogleSheetsPreviewService sheets,
                                   FanpagePendingJobRecoveryService recovery, FanpageMultiMediaRunService multiMedia,
                                   @Value("${app.runtime.role:api}") String role,
                                   @Value("${app.facebook.sheet-run.test-publish-time:09:00}") String publishTime,
                                   @Value("${app.excel.auto-publish-enabled:false}") boolean plannerEnabled) {
        this.access = access;
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.importer = importer;
        this.runs = runs;
        this.audit = audit;
        this.sheets = sheets;
        this.recovery = recovery;
        this.multiMedia = multiMedia;
        this.role = role;
        this.publishTime = LocalTime.parse(publishTime);
        this.plannerEnabled = plannerEnabled;
    }

    public record Progress(String phase, int scannedRows, Integer totalRows, Integer eligibleRows,
                           int preparedRows, int jobsCreated, int batchLimit) {
    }

    private record LiveProgress(UUID workspace, String url, Progress value) {
    }

    // Display-only snapshot. Existing database job counts remain the source of truth.
    private volatile LiveProgress liveProgress;

    public record Status(String state, String message, boolean enabled, long processing, long futurePending, UUID runId,
                         Progress progress, List<UUID> selectedPageIds, Long totalJobs, Long publishedJobs,
                         Long pendingJobs, Long linksInDb, Long sheetConfirmedJobs, String nextScheduledAt, String lastPublishedAt,
                         String serverTime, Integer intervalMinutes) {
        public Status(String state,String message,boolean enabled,long processing,long futurePending,UUID runId,Progress progress) {
            this(state,message,enabled,processing,futurePending,runId,progress,List.of(),null,null,null,null,null,null,null,null,null);
        }
    }

    private void progress(Task t, Progress p) {
        liveProgress = new LiveProgress(t.workspace(), t.url(), p);
    }

    private Progress currentProgress(UUID workspace, String url, String state) {
        var current = liveProgress;
        return "PREPARING".equals(state) && current != null && workspace.equals(current.workspace()) && url.equals(current.url()) ? current.value() : null;
    }

    private record Task(UUID workspace, String url, UUID actor, String state, UUID connection, UUID run) {
    }

    private record Source(UUID rowId, UUID postId, String content, String topic, UUID account, String page,
                          LocalDate date,
                          String sourceStatus, String sourceUrl, String processingStatus) {
    }

    private static ApiException blocked(String s) {
        return new ApiException(HttpStatus.CONFLICT, s);
    }

    private static String canonical(String value) {
        if (value == null || value.length() > 2048)
            throw new ApiException(HttpStatus.BAD_REQUEST, "Thiếu link Google Sheets");
        var m = URL.matcher(value.trim());
        var g = GID.matcher(value.trim());
        if (!m.matches() || !g.find()) throw new ApiException(HttpStatus.BAD_REQUEST, "Link Sheet phải có gid của tab");
        String gid = g.group(1);
        while (g.find())
            if (!gid.equals(g.group(1))) throw new ApiException(HttpStatus.BAD_REQUEST, "gid không nhất quán");
        return "https://docs.google.com/spreadsheets/d/" + m.group(1) + "/edit?gid=" + gid;
    }

    public Status start(UUID w, String url) { return start(w,url,null); }

    public Status start(UUID w, String url, List<UUID> expectedPages) {
        access.admin(w);
        runs.requireAutoStartConfigured();
        if (!plannerEnabled) throw blocked("Bật --app.excel.auto-publish-enabled=true trong Program arguments.");
        String u = canonical(url);
        return Objects.requireNonNull(tx.execute(s -> {
        // Same lock as preparation: a new scope cannot race an import of this Workspace.
        db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs,n)->1,"fanpage-sheet-preparation:"+w);
        Task current=load(w,u,true);
        List<UUID> saved=FanpageSourceTargets.forUrl(db,w,u);
        if(current!=null && Set.of("QUEUED","PREPARING","RUNNING").contains(current.state())) return status(w,u);
        if(saved.isEmpty()) {
            // Do not reroute previously imported Posts, including disabled links.
            Boolean linked=db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections c JOIN google_sheet_import_links l
                    ON l.connection_id=c.id AND l.workspace_id=c.workspace_id
                    WHERE c.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=? AND NOT c.threads_isolated)
                """,Boolean.class,w,sheetId(u),gid(u));
            if(Boolean.TRUE.equals(linked) || (current!=null && current.run()!=null))
                throw blocked("Sheet có liên kết Fanpage cũ chưa lưu danh sách đích; cần đối soát trước khi chuyển sang tự phân bổ tất cả Fanpage.");
        }
        List<UUID> authoritative=saved.isEmpty()?FanpageSourceTargets.allConnected(db,w):saved;
        List<UUID> selected=FanpageSourceTargets.confirmSnapshot(authoritative,expectedPages);
        FanpageSourceTargets.requireConnected(db,w,selected);
        if(multiMedia.enabled()) db.update("""
                UPDATE fanpage_media_preparations f SET receipt_error=NULL FROM google_sheet_connections c
                WHERE c.id=f.connection_id AND c.workspace_id=f.workspace_id AND f.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=?
                 AND f.receipt_written_at IS NULL AND f.receipt_error IS NOT NULL
                 AND (SELECT count(*) FROM fanpage_media_parts t JOIN publishing_jobs j ON j.id=t.publishing_job_id WHERE t.preparation_id=f.id AND j.status='PUBLISHED' AND j.published_at IS NOT NULL)=f.part_count
                """,w,sheetId(u),gid(u));
        db.update("""
                INSERT INTO fanpage_auto_start(workspace_id,sheet_url,actor_id,state,message,selected_page_ids)
                VALUES (?,?,?,'QUEUED','Đã nhận yêu cầu; server sẽ chuẩn bị Sheet và lịch.',?)
                ON CONFLICT(workspace_id,sheet_url) DO UPDATE SET actor_id=EXCLUDED.actor_id,
                    state='QUEUED',message=EXCLUDED.message,selected_page_ids=EXCLUDED.selected_page_ids,updated_at=NOW()
                WHERE fanpage_auto_start.state IN ('PAUSED','FAILED','COMPLETED')
                """, w, u, access.userId(),FanpageSourceTargets.encode(selected));
        return status(w, u);
        }));
    }

    public Status status(UUID w, String url) {
        access.admin(w);
        String u = canonical(url);
        var list = db.query("""
                SELECT t.state,t.message,t.run_id,COALESCE(g.enabled,false),
                  (SELECT COUNT(*) FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                   WHERE b.bulk_run_id=t.run_id AND j.status='PROCESSING'),
                  (SELECT COUNT(*) FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                   WHERE b.bulk_run_id=t.run_id AND j.status='PENDING' AND j.scheduled_at>NOW()),
                  t.selected_page_ids, stats.total, stats.published, stats.pending, stats.links,stats.confirmed,
                  stats.next_at, stats.last_at, NOW(), c.fanpage_interval_minutes
                FROM fanpage_auto_start t LEFT JOIN fanpage_pilot_control g ON g.run_id=t.run_id
                LEFT JOIN google_sheet_connections c ON c.id=t.connection_id AND c.workspace_id=t.workspace_id
                LEFT JOIN LATERAL (
                    SELECT count(*) total,count(*) FILTER(WHERE j.status='PUBLISHED') published,
                      count(*) FILTER(WHERE j.status='PENDING') pending,
                      count(*) FILTER(WHERE j.status='PUBLISHED' AND nullif(btrim(j.published_url),'') IS NOT NULL) links,
                      count(*) FILTER(WHERE j.status='PUBLISHED' AND (
                        EXISTS(SELECT 1 FROM google_sheet_writeback_audit wa
                            JOIN google_sheet_resolved_rows m ON m.connection_id=wa.connection_id
                              AND m.sheet_row_number=wa.source_row_number AND m.workspace_id=t.workspace_id
                            WHERE wa.connection_id=t.connection_id AND wa.platform='FACEBOOK_PAGE'
                              AND m.post_id=j.post_id AND wa.external_post_id=j.external_post_id AND wa.published_url=j.published_url)
                        OR EXISTS(SELECT 1 FROM fanpage_media_parts mp JOIN fanpage_media_preparations f ON f.id=mp.preparation_id
                            WHERE mp.publishing_job_id=j.id AND f.connection_id=t.connection_id AND f.workspace_id=t.workspace_id
                              AND f.receipt_written_at IS NOT NULL)
                      )) confirmed,
                      min(j.scheduled_at) FILTER(WHERE j.status='PENDING') next_at,
                      max(j.published_at) FILTER(WHERE j.status='PUBLISHED') last_at
                    FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                    WHERE b.bulk_run_id=t.run_id
                ) stats ON true
                WHERE t.workspace_id=? AND t.sheet_url=?
                """, (r, n) -> new Status(r.getString(1), r.getString(2), r.getBoolean(4), r.getLong(5), r.getLong(6), r.getObject(3, UUID.class), currentProgress(w, u, r.getString(1)),
                  FanpageSourceTargets.decode(r.getString(7)),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),
                  iso(r.getObject(13,OffsetDateTime.class)),iso(r.getObject(14,OffsetDateTime.class)),iso(r.getObject(15,OffsetDateTime.class)),r.getObject(16,Integer.class)), w, u);
        if (!list.isEmpty()) return list.getFirst();
        var p = runs.status(w, new FanpagePilotControlController.Request(u));
        return new Status(p.enabled() ? "RUNNING" : "IDLE", p.enabled() ? "Đợt LIVE cũ đang bật." : "Chưa có yêu cầu tự động.", p.enabled(), p.processing(), p.futurePending(), null, null);
    }

    private static String iso(OffsetDateTime value) {return value==null?null:value.toInstant().toString();}

    public Status pause(UUID w, String url) {
        access.admin(w);
        String u = canonical(url);
        tx.executeWithoutResult(s -> {
            Task t = load(w, u, true);
            if (t == null) {
                runs.pause(w, new FanpagePilotControlController.Request(u));
                return;
            }
            // Serialize the final activation with Pause. During media preparation jobs may be created,
            // but a paused task cannot activate them.
            runs.pause(w, new FanpagePilotControlController.Request(u));
            state(t, "PAUSED", "Đã tạm dừng; job đang gửi có thể hoàn tất.");
        });
        return status(w, u);
    }

    private Task load(UUID w, String u, boolean lock) {
        var list = db.query("SELECT workspace_id,sheet_url,actor_id,state,connection_id,run_id FROM fanpage_auto_start WHERE workspace_id=? AND sheet_url=?" + (lock ? " FOR UPDATE" : ""), FanpageAutoStartService::task, w, u);
        return list.isEmpty() ? null : list.getFirst();
    }

    private static Task task(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Task(r.getObject(1, UUID.class), r.getString(2), r.getObject(3, UUID.class), r.getString(4), r.getObject(5, UUID.class), r.getObject(6, UUID.class));
    }

    private void state(Task t, String state, String message) {
        db.update("UPDATE fanpage_auto_start SET state=?,message=?,updated_at=NOW() WHERE workspace_id=? AND sheet_url=?", state, message, t.workspace(), t.url());
    }

    private boolean preparing(Task t) {
        Task current = load(t.workspace(), t.url(), false);
        return current != null && "PREPARING".equals(current.state());
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    public void tick() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if (!"api".equalsIgnoreCase(role) || !working.compareAndSet(false, true)) return;
            try {
                executor.submit(() -> {
                    try (var taskLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
                        if (taskLease == null) return;
                        tickLocked();
                    } finally {
                        working.set(false);
                    }
                });
            } catch (RejectedExecutionException ex) {
                working.set(false);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private void tickLocked() {
        // A session lock covers the non-transactional, potentially lengthy media work.
        // PostgreSQL releases it if the process dies; PREPARING tasks are rechecked on restart.
        try (Connection lock = Objects.requireNonNull(db.getDataSource()).getConnection()) {
            try (var q = lock.prepareStatement("SELECT pg_try_advisory_lock(830154372)"); var r = q.executeQuery()) {
                if (!r.next() || !r.getBoolean(1)) return;
            }
            try {
                var tasks = db.query("""
                        SELECT workspace_id,sheet_url,actor_id,state,connection_id,run_id FROM fanpage_auto_start
                        WHERE state IN ('QUEUED','PREPARING','RUNNING')
                        ORDER BY CASE WHEN state='RUNNING' THEN 1 ELSE 0 END,updated_at
                        """, FanpageAutoStartService::task);
                for (var task : tasks) process(task);
            } finally {
                try (var q = lock.prepareStatement("SELECT pg_advisory_unlock(830154372)")) {
                    q.execute();
                }
            }
        } catch (Exception ex) {
            LoggerFactory.getLogger(getClass()).warn("Fanpage auto-start worker tick failed", ex);
        }
    }

    private void process(Task t) {
        try {
            String userRole = db.queryForObject("SELECT role FROM users WHERE id=?", String.class, t.actor());
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(t.actor().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_" + userRole))));
            SecurityContextHolder.setContext(context);
            access.admin(t.workspace());
            runs.requireAutoStartConfigured();
            if (!plannerEnabled) throw blocked("Excel Auto Publish đang tắt.");
            var req = new FanpagePilotControlController.Request(t.url());
            if (!"RUNNING".equals(t.state())) FanpageSourceTargets.requireConnected(db,t.workspace(),FanpageSourceTargets.forUrl(db,t.workspace(),t.url()));
            if ("RUNNING".equals(t.state())) {
                tx.executeWithoutResult(s -> {
                    Task current = load(t.workspace(), t.url(), true);
                    if (current == null || !"RUNNING".equals(current.state())) return;
                    var p = runs.status(t.workspace(), req);
                    if ("COMPLETED".equals(p.state())) {
                        if(multiMedia.isMultiRun(current.run())) {
                            long incomplete=Objects.requireNonNull(db.queryForObject("SELECT count(*) FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id WHERE b.bulk_run_id=? AND j.status<>'PUBLISHED'",Long.class,current.run()));
                            if(incomplete>0){runs.pause(t.workspace(),req);state(current,"FAILED","Có bài thành phần bị hủy; cần đối soát, không tự đăng lại.");return;}
                            long errors=Objects.requireNonNull(db.queryForObject("""
                                SELECT count(DISTINCT f.id) FROM facebook_bulk_run_jobs b JOIN fanpage_media_parts t ON t.publishing_job_id=b.publishing_job_id
                                JOIN fanpage_media_preparations f ON f.id=t.preparation_id WHERE b.bulk_run_id=? AND f.receipt_error IS NOT NULL
                                """,Long.class,current.run()));
                            if(errors>0){runs.pause(t.workspace(),req);state(current,"FAILED","Đã đăng bài nhưng "+errors+" dòng cần đối soát link I; không đăng lại.");return;}
                            long pending=Objects.requireNonNull(db.queryForObject("""
                                SELECT count(DISTINCT f.id) FROM facebook_bulk_run_jobs b JOIN fanpage_media_parts t ON t.publishing_job_id=b.publishing_job_id
                                JOIN fanpage_media_preparations f ON f.id=t.preparation_id WHERE b.bulk_run_id=? AND f.receipt_written_at IS NULL
                                """,Long.class,current.run()));
                            if(pending>0){state(current,"RUNNING","Đã đăng đủ; đang đồng bộ link I cho "+pending+" dòng.");return;}
                        }
                        runs.pause(t.workspace(), req);
                        db.update("UPDATE fanpage_auto_start SET run_id=NULL WHERE workspace_id=? AND sheet_url=?", t.workspace(), t.url());
                        state(t, "QUEUED", "Đợt trước đã kết thúc; chuẩn bị đợt tiếp theo.");
                    } else if (!p.enabled() || Set.of("REVIEW_OR_NOT_RUNNING", "WORKER_OR_SCOPE_DISABLED", "LINK_CHANGED", "SHEET_NOT_LINKED_TO_RUN", "NO_FUTURE_PLAN").contains(p.state())) {
                        if (p.enabled()) runs.pause(t.workspace(), req);
                        state(t, "PAUSED", "Đợt cần đối soát: " + p.state());
                    }
                });
                return;
            }
            boolean claimed = Boolean.TRUE.equals(tx.execute(s -> {
                Task current = load(t.workspace(), t.url(), true);
                if (current == null || !Set.of("QUEUED", "PREPARING").contains(current.state())) return false;
                progress(t, new Progress("SCANNING", 0, null, null, 0, 0, LIMIT));
                state(current, "PREPARING", "Đang đọc Sheet, kiểm tra và chuẩn bị job.");
                return true;
            }));
            if (!claimed) return;
            var p = runs.status(t.workspace(), req);
            if (p.processing() > 0 && !p.enabled()) {
                defer(t, "Đang chờ job đang gửi kết thúc; chưa đổi lịch.");
                return;
            }
            if (p.enabled()) {
                activate(t, req);
                return;
            }
            // An unfinished paused run is not a reason to skip planning other Pages.
            UUID pausedRun = recovery.hasPausedPendingRun(t.workspace(), sheetId(t.url()), gid(t.url()), t.run()) ? t.run() : null;
            if(pausedRun!=null && multiMedia.isMultiRun(pausedRun)) {
                tx.executeWithoutResult(s->{
                    Task current=load(t.workspace(),t.url(),true);
                    if(current==null||!"PREPARING".equals(current.state()))return;
                    if(current.connection()==null||!pausedRun.equals(current.run()))throw blocked("Multi-media run changed");
                    multiMedia.repack(t.workspace(),current.connection(),pausedRun);
                    if(!runs.resume(t.workspace(),req).enabled())throw blocked("Multi-media resume blocked");
                    state(current,"RUNNING","Đã xếp lại lịch các phần chưa đăng; giữ nguyên các bài đã đăng.");
                });
                return;
            }
            // Preserve the existing recovery workflow before importing new Posts.
            boolean recoveryAllowed = Boolean.TRUE.equals(tx.execute(s -> {
                Task current = load(t.workspace(), t.url(), true);
                if (current == null || !"PREPARING".equals(current.state())) return false;
                if (pausedRun == null) recovery.recover(t.workspace(), sheetId(t.url()), gid(t.url()));
                return true;
            }));
            if (!recoveryAllowed) return;
            LocalDate day = nextDay();
            var imported = importer.prepareWithProgress(t.workspace(), new FanpageSheetBatchPreparationController.Request(t.url(), day, publishTime, null, null, true),
                    p0 -> progress(t, new Progress(p0.phase(), p0.scannedRows(), p0.totalRows(), p0.eligibleRows(), p0.preparedRows(), 0, LIMIT)));
            int importedCount = imported.imports().stream().mapToInt(FanpageSheetBatchPreparationController.Imported::importedRows).sum();
            progress(t, new Progress("PLANNING", imported.totalRows(), imported.totalRows(), imported.eligibleRows(), importedCount, 0, LIMIT));
            db.update("UPDATE fanpage_auto_start SET connection_id=? WHERE workspace_id=? AND sheet_url=?", imported.connectionId(), t.workspace(), t.url());
            if (!preparing(t)) return;
            long linked = Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM google_sheet_import_links WHERE workspace_id=? AND connection_id=? AND enabled", Long.class, t.workspace(), imported.connectionId()));
            if (linked == 0) {
                Map<String, Long> reasons = new TreeMap<>();
                Map<String, List<Integer>> examples = new TreeMap<>();
                for (var rejection : imported.rejected()) {
                    String reason = Objects.toString(rejection.reason(), "Không rõ nguyên nhân");
                    reasons.merge(reason, 1L, Long::sum);
                    var rows = examples.computeIfAbsent(reason, k -> new ArrayList<>());
                    if (rows.size() < 3) rows.add(rejection.row());
                }
                var details = new StringJoiner("; ");
                reasons.forEach((reason, count) -> details.add(reason + ": " + count + " dòng (ví dụ " + examples.get(reason) + ")"));
                String message = "Không có import Fanpage liên kết. Tổng dòng: " + imported.totalRows()
                        + "; đủ điều kiện: " + imported.eligibleRows() + "; bị loại: " + imported.rejected().size()
                        + (reasons.isEmpty() ? "; kiểm tra tab và liên kết import." : ". Lý do: " + details);
                finish(t, "FAILED", message);
                return;
            }
            // Multipart rows use an atomic, separately scoped run and the same existing publisher.
            if(pausedRun==null && multiMedia.enabled()) {
                var prepared=multiMedia.prepare(t.workspace(),imported.connectionId(),t.url(),()->preparing(t));
                if(!preparing(t))return;
                if(!prepared.isEmpty()) {
                    tx.executeWithoutResult(s->{
                        Task current=load(t.workspace(),t.url(),true);
                        if(current==null||!"PREPARING".equals(current.state()))return;
                        var ids=multiMedia.materialize(t.workspace(),imported.connectionId(),t.url(),prepared);
                        UUID run= runs.activateMultiMedia(t.workspace(),req,imported.connectionId(),ids);
                        db.update("UPDATE fanpage_auto_start SET connection_id=?,run_id=? WHERE workspace_id=? AND sheet_url=?",imported.connectionId(),run,t.workspace(),t.url());
                        state(current,"RUNNING","Đã lập lịch "+ids.size()+" bài đa media; worker đăng theo lịch từng Fanpage.");
                    });
                    return;
                }
            }
            if(pausedRun!=null && multiMedia.enabled()) { activate(t,req); return; }
            // Existing pending jobs consume their own Page's budget, not the whole Sheet's.
            // Do not activate a partial draft before the other linked Pages have been planned.
            // One bounded run per tab, with a separate budget for each linked Page.
            // Keep the imported date-only clock unchanged; only expired allocation uses a fresh start.
            int pageLimit = FanpageSchedulePolicy.read(db,t.workspace(),imported.connectionId()).maxPostsPerDay();
            long pageCount = Objects.requireNonNull(db.queryForObject("""
                    SELECT COUNT(DISTINCT e.social_account_id) FROM google_sheet_import_links l
                    JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id
                    WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
                    """,Long.class,t.workspace(),imported.connectionId()));
            int runLimit=(int)Math.min(LIMIT,pageCount*pageLimit);
            Map<UUID,Integer> accountCreated=new HashMap<>();
            db.query("""
                    SELECT a.id, COUNT(DISTINCT j.id) AS total
                    FROM google_sheet_import_links l
                    JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN excel_import_rows r ON r.import_id=e.id
                    JOIN publishing_jobs j ON j.post_id=r.post_id AND j.social_account_id=e.social_account_id
                    JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=l.workspace_id
                    WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                      AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND j.status='PENDING'
                    GROUP BY a.id
                    """, (rs,n)->Map.entry(rs.getObject(1,UUID.class),rs.getInt(2)),t.workspace(),imported.connectionId())
                    .forEach(entry->accountCreated.put(entry.getKey(),entry.getValue()));
            int existing = accountCreated.values().stream().mapToInt(Integer::intValue).sum();
            int remaining=Math.max(0,runLimit-existing);
            int initialRemaining=remaining;
            Set<UUID> attempted = new HashSet<>();
            while (remaining > 0 && preparing(t)) {
                ZonedDateTime allocationStart = ZonedDateTime.now(VN).plusMinutes(21).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
                var preview = runs.prepareJobsForAutoStart(t.workspace(), pausedRun, new FanpagePilotControlController.PrepareJobsRequest(t.url(), allocationStart.toLocalDate(), allocationStart.toLocalTime(), Math.min(pageLimit,remaining), false, Map.of()));
                var candidate = preview.imports().stream().filter(x -> !attempted.contains(x.importId()) && x.result() != null && accountCreated.getOrDefault(x.result().socialAccountId(),0)<pageLimit && x.result().keepOriginal() + x.result().rescheduled() > 0).findFirst().orElse(null);
                if (candidate == null) {
                    var problem = preview.imports().stream().filter(x -> x.error() != null || (x.result() != null && x.result().blocked() > 0)).findFirst().orElse(null);
                    if (problem != null)
                        throw blocked("Lập lịch bị chặn cho import " + problem.importId() + ": " + Objects.toString(problem.error(), "có dòng BLOCKED"));
                    break;
                }
                int budget=Math.min(remaining,pageLimit-accountCreated.getOrDefault(candidate.result().socialAccountId(),0));
                if (budget != preview.maxRows()) {
                    UUID id=candidate.importId();
                    preview=runs.prepareJobsForAutoStart(t.workspace(), pausedRun,new FanpagePilotControlController.PrepareJobsRequest(t.url(),allocationStart.toLocalDate(),allocationStart.toLocalTime(),budget,false,Map.of()));
                    candidate=preview.imports().stream().filter(x->id.equals(x.importId()) && x.result()!=null).findFirst().orElseThrow(()->blocked("Import thay đổi khi chia quota Page."));
                }
                if (candidate.result().blocked() > 0)
                    throw blocked("Import có dòng BLOCKED: " + candidate.importId() + "; chưa xác nhận.");
                attempted.add(candidate.importId());
                boolean repaired = verifySource(t, imported.connectionId(), candidate.result());
                if (repaired) {
                    preview = runs.prepareJobsForAutoStart(t.workspace(), pausedRun, new FanpagePilotControlController.PrepareJobsRequest(t.url(), allocationStart.toLocalDate(), allocationStart.toLocalTime(), budget, false, Map.of()));
                    UUID id = candidate.importId();
                    candidate = preview.imports().stream().filter(x -> id.equals(x.importId()) && x.result() != null).findFirst().orElseThrow(() -> blocked("Import thay đổi sau đối soát ngày F."));
                    if (candidate.result().blocked() > 0 || verifySource(t, imported.connectionId(), candidate.result()))
                        throw blocked("Dữ liệu import thay đổi; xem lại Sheet.");
                }
                if (!preparing(t)) return;
                var confirmed = runs.prepareJobsForAutoStart(t.workspace(), pausedRun, new FanpagePilotControlController.PrepareJobsRequest(t.url(), preview.startDate(), preview.startTime(), budget, true, Map.of(candidate.importId(), candidate.result().previewToken())));
                if (confirmed.imports().stream().anyMatch(x -> x.error() != null || x.result() == null || x.result().blocked() > 0) || confirmed.createdJobs() == 0)
                    throw blocked("Tạo job chưa hoàn tất cho import " + candidate.importId() + "; xem log và đối soát. Không tự tạo lại job đã lưu.");
                remaining -= confirmed.createdJobs();
                accountCreated.merge(candidate.result().socialAccountId(),confirmed.createdJobs(),Integer::sum);
                progress(t, new Progress("PLANNING", imported.totalRows(), imported.totalRows(), imported.eligibleRows(), importedCount, runLimit - remaining, runLimit));
                if (remaining < 0) throw blocked("Vượt giới hạn đợt; cần đối soát.");
            }
            if (!preparing(t)) return;
            // Preparation of many media assets can consume the original lead time.
            // Reuse the existing guarded recovery; it never touches attempted/published jobs.
            if (pausedRun != null) {
                // Final transaction repacks both old and new jobs, appends verified membership,
                // validates the entire Sheet and only then enables the existing run.
                activate(t, req);
                return;
            }
            if (remaining != initialRemaining || pendingUnlinked(t, imported.connectionId()) > 0) {
                boolean stillPreparing=Boolean.TRUE.equals(tx.execute(s -> {
                    Task current=load(t.workspace(),t.url(),true);
                    if(current==null||!"PREPARING".equals(current.state()))return false;
                    recovery.recover(t.workspace(),sheetId(t.url()),gid(t.url()));
                    return true;
                }));
                if(!stillPreparing)return;
            }
            var report = audit.preview(t.workspace(), new FanpageSheetAuditController.Request(t.url()));
            if (report.draft() != null && !report.draft().rows().isEmpty()) {
                if (report.draft().rows().size() != pendingUnlinked(t, imported.connectionId()))
                    throw blocked("Một phần job chưa qua audit; không bật đợt thiếu Page.");
                activate(t, req);
                return;
            }
            if (remaining != initialRemaining || pendingUnlinked(t, imported.connectionId()) > 0)
                throw blocked("Job đã lưu nhưng audit chưa cho phép chạy: " + report.counts() + ". Kiểm tra ngày F, token, media và đích đăng.");
            if (report.counts().getOrDefault("PUBLISHED_NO_I", 0) > 0)
                throw blocked("Có bài đã đăng nhưng thiếu link I; cần đối soát writeback.");
            finish(t, "COMPLETED", "Không còn job mới đủ điều kiện; xem Sheet và lịch sử để kiểm tra các dòng bị bỏ qua.");
        } catch (Exception ex) {
            LoggerFactory.getLogger(getClass()).warn("Fanpage auto-start stopped for workspace {}", t.workspace(), ex);
            try {
                tx.executeWithoutResult(st -> {
                    Task current = load(t.workspace(), t.url(), true);
                    if (current == null || !Set.of("PREPARING", "RUNNING").contains(current.state())) return;
                    // Fail closed even if the original admin has lost workspace access.
                    if (current.run() != null) {
                        com.socialhub.publishingjob.bulk.service.FanpageSheetRunScope.lock(db);
                        db.update("UPDATE fanpage_pilot_control SET enabled=FALSE,updated_at=NOW() WHERE run_id=? AND workspace_id=? AND connection_id=?", current.run(), current.workspace(), current.connection());
                    }
                    state(current, "FAILED", ex instanceof ApiException ? ex.getMessage() : "Xử lý thất bại; xem log Fanpage auto-start. Job đã lưu không bị xóa.");
                });
            } catch (Exception ignored) {
                LoggerFactory.getLogger(getClass()).warn("Could not persist failure state", ignored);
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private LocalDate nextDay() {
        var now = ZonedDateTime.now(VN);
        var day = now.toLocalDate();
        return day.atTime(publishTime).atZone(VN).isAfter(now.plusMinutes(15)) ? day : day.plusDays(1);
    }

    private void defer(Task t, String message) {
        finish(t, "QUEUED", message);
    }

    private void finish(Task t, String next, String message) {
        tx.executeWithoutResult(s -> {
            Task current = load(t.workspace(), t.url(), true);
            if (current != null && !"PAUSED".equals(current.state())) state(current, next, message);
        });
    }

    private long pendingUnlinked(Task t, UUID c) {
        return Objects.requireNonNull(db.queryForObject("""
                SELECT COUNT(DISTINCT j.id) FROM google_sheet_import_links l JOIN excel_import_rows r ON r.import_id=l.import_id
                JOIN publishing_jobs j ON j.post_id=r.post_id JOIN social_accounts a ON a.id=j.social_account_id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled AND a.platform='FACEBOOK_PAGE'
                  AND j.status='PENDING' AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id)
                """, Long.class, t.workspace(), c));
    }

    private void activate(Task t, FanpagePilotControlController.Request req) {
        tx.executeWithoutResult(s -> {
            Task current = load(t.workspace(), t.url(), true);
            if (current == null || !"PREPARING".equals(current.state())) return;
            if (recovery.hasPausedPendingRun(current.workspace(), sheetId(current.url()), gid(current.url()), current.run())) {
                // User initiated Start/Resume. Repack only this paused run; resume failure rolls back schedule changes.
                var recovered = recovery.repackPausedRun(current.workspace(), sheetId(current.url()), gid(current.url()), current.run());
                long additional = pendingUnlinked(current, recovered.connectionId());
                if (additional > 0) {
                    var plan = audit.preview(current.workspace(), new FanpageSheetAuditController.Request(current.url())).draft();
                    if (plan == null || plan.rows().size() != additional || !recovered.connectionId().equals(plan.connectionId()))
                        throw blocked("Job bổ sung chưa qua audit đầy đủ; chưa bật đợt LIVE.");
                    audit.appendApprovedJobs(current.workspace(), current.run(), plan);
                }
            }
            var p = runs.resume(t.workspace(), req);
            if (!p.enabled()) throw blocked("Đợt LIVE chưa được bật: " + p.state());
            var ids = db.query("""
                    SELECT g.connection_id,g.run_id FROM fanpage_pilot_control g JOIN google_sheet_connections c ON c.id=g.connection_id
                    WHERE g.workspace_id=? AND g.enabled AND c.spreadsheet_id=? AND c.tab_gid=?
                    """, (r, n) -> new UUID[]{r.getObject(1, UUID.class), r.getObject(2, UUID.class)}, t.workspace(), sheetId(t.url()), gid(t.url()));
            if (ids.size() != 1) throw blocked("Không xác định được đợt LIVE của đúng tab.");
            db.update("UPDATE fanpage_auto_start SET connection_id=?,run_id=? WHERE workspace_id=? AND sheet_url=?", ids.getFirst()[0], ids.getFirst()[1], t.workspace(), t.url());
            state(t, "RUNNING", "Đã bật đợt LIVE; worker đăng khi tới lịch. Theo hạn mức riêng của từng Fanpage.");
        });
    }

    private static String sheetId(String url) {
        var m = URL.matcher(url);
        if (!m.matches()) throw blocked("URL không hợp lệ");
        return m.group(1);
    }

    private static String gid(String url) {
        var m = GID.matcher(url);
        if (!m.find()) throw blocked("gid không hợp lệ");
        return m.group(1);
    }

    private static LocalDate parseDate(String v) {
        for (String pattern : List.of("d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd"))
            try {
                return LocalDate.parse(v, DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT));
            } catch (DateTimeException ignored) {
            }
        throw blocked("Ngày F phải là ngày hợp lệ, ví dụ 29-11-2026.");
    }

    /**
     * Verify exact current row before creating a job. Recover missing source dates only for verified,
     * never-scheduled imports, without rewriting Sheet or modifying a non-null historic date.
     */
    private boolean verifySource(Task t, UUID connection, BatchPlanResult plan) {
        String tab = db.queryForObject("SELECT tab_name FROM google_sheet_connections WHERE id=? AND workspace_id=?", String.class, connection, t.workspace());
        if (tab == null || tab.isBlank() || tab.contains("'") || tab.contains("\n") || tab.contains("\r"))
            throw blocked("Tên tab không hợp lệ.");
        Map<Integer, List<String>> cells = new HashMap<>();
        Set<Integer> blocks = new TreeSet<>();
        blocks.add(1);
        var chosen = plan.rows().stream().filter(r -> Set.of("KEEP_ORIGINAL", "RESCHEDULED").contains(r.action())).toList();
        Map<UUID, Integer> resolved = new HashMap<>();
        for (var row : chosen) {
            var matches = db.queryForList("""
                    SELECT sheet_row_number FROM google_sheet_resolved_rows
                    WHERE workspace_id=? AND connection_id=? AND import_id=?
                      AND excel_row_id=? AND post_id=? AND excel_row_number=?
                    """, Integer.class, t.workspace(), connection, plan.importId(),
                    row.excelRowId(), row.postId(), row.sourceRowNumber());
            if (matches.size() != 1)
                throw blocked("Excel row " + row.sourceRowNumber() + ": no unique Sheet mapping.");
            int sheetRow = matches.getFirst();
            resolved.put(row.excelRowId(), sheetRow);
            blocks.add(1 + ((sheetRow - 1) / 200) * 200);
        }
        for (int first : blocks) {
            var page = sheets.preview(t.workspace(), new GoogleSheetsDto.PreviewRequest(t.url(), "'" + tab + "'!A" + first + ":M" + (first + 199)));
            for (var row : page.rows()) cells.put(row.rowNumber(), row.cells());
        }
        if (!FanpageSheetBatchRows.header(cells.get(1))) throw blocked("Header Sheet không đúng mẫu.");
        var accounts = db.query("SELECT id,display_name FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE' AND status='CONNECTED'", (r, n) -> new FanpageSheetBatchRows.Page(r.getObject(1, UUID.class), r.getString(2)), t.workspace());
        var selected=FanpageSourceTargets.forConnection(db,t.workspace(),connection);
        Map<UUID, LocalDate> repairs = new LinkedHashMap<>();
        for (var row : chosen) {
            int sheetRow = resolved.get(row.excelRowId());
            var v = cells.get(sheetRow);
            var source = db.query("""
                    SELECT r.id,p.id,p.content,p.topic,e.social_account_id,a.display_name,r.source_publish_date,r.source_status,r.source_published_url,r.processing_status
                    FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                    JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id
                    JOIN google_sheet_resolved_rows m ON m.connection_id=l.connection_id AND m.workspace_id=l.workspace_id AND m.import_id=r.import_id AND m.excel_row_id=r.id
                    WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled AND e.id=? AND r.id=? AND r.source_row_number=?
                      AND m.sheet_row_number=?
                      AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
                      AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id AND j.social_account_id=a.id)
                    """, (r, n) -> new Source(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3), r.getString(4), r.getObject(5, UUID.class), r.getString(6), r.getObject(7, LocalDate.class), r.getString(8), r.getString(9), r.getString(10)), t.workspace(), connection, plan.importId(), row.excelRowId(), row.sourceRowNumber(), sheetRow);
            if (v == null || source.size() != 1)
                throw blocked("Dòng " + sheetRow + " không có ánh xạ nguồn duy nhất.");
            Source a = source.getFirst();
            String topic = FanpageSheetBatchRows.topic(FanpageSheetBatchRows.cell(v, 2));
            var targets = FanpageSheetBatchRows.matchingPages(accounts,FanpageSheetBatchRows.cell(v,2),sheetRow,selected);
            if (!a.postId().equals(row.postId()) || !a.account().equals(plan.socialAccountId()) || targets.size() != 1 || !targets.getFirst().id().equals(a.account())
                    || !Objects.equals(a.content(), FanpageSheetBatchRows.cell(v, 1)) || !(selected.isEmpty()?FanpageSheetBatchRows.topic(Objects.toString(a.topic(), "")).equals(topic):Objects.toString(a.topic(), "").trim().equals(FanpageSheetBatchRows.cell(v,2)))
                    || !com.socialhub.googlesheets.service.SheetPlatformStatus.fanpageEligible(FanpageSheetBatchRows.cell(v,6), FanpageSheetBatchRows.cell(v,7), FanpageSheetBatchRows.cell(v,8), FanpageSheetBatchRows.cell(v,11))
                    || !com.socialhub.googlesheets.service.SheetPlatformStatus.fanpageEligible(a.sourceStatus(), a.sourceUrl(), "", "") || !Set.of("IMPORTED", "AUTO_BLOCKED").contains(a.processingStatus()))
                throw blocked("Dòng " + sheetRow + " đã thay đổi nội dung, Topic, trạng thái hoặc link.");
            var refs = db.query("SELECT source_url,public_url,media_type FROM post_media WHERE post_id=? ORDER BY display_order,id", (r, n) -> new String[]{r.getString(1), r.getString(2), r.getString(3)}, a.postId());
            if (!FanpageSheetBatchRows.matchesMedia(cells.get(1),v,refs))
                throw blocked("Media không khớp dòng " + sheetRow);
            LocalDate date = parseDate(FanpageSheetBatchRows.cell(v, 5));
            if (a.date() == null) repairs.put(a.rowId(), date);
            else if (!a.date().equals(date))
                throw blocked("Ngày F đã đổi so với import tại dòng " + sheetRow + "; cần đối soát.");
        }
        if (repairs.isEmpty()) return false;
        tx.executeWithoutResult(s -> {
            Task current = load(t.workspace(), t.url(), true);
            if (current == null || !"PREPARING".equals(current.state())) throw blocked("Đã tạm dừng.");
            repairs.forEach((id, date) -> {
                if (db.update("""
                        UPDATE excel_import_rows r SET source_publish_date=? WHERE r.id=? AND r.source_publish_date IS NULL
                        AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=r.post_id)
                        """, date, id) != 1) throw blocked("Import đã thay đổi khi khôi phục ngày F.");
            });
        });
        return true;
    }
}
