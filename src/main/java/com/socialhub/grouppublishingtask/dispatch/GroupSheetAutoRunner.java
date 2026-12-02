package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
import com.socialhub.grouppublishingtask.excel.GroupSheetQuickPlanController;
import com.socialhub.grouppublishingtask.excel.GroupWritebackTargetService;
import com.socialhub.security.AccessService;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Explicit admin authorization for one linked tab and Group, using existing durable Unipile dispatch.
 */
@Service
public class GroupSheetAutoRunner {
    private final JdbcTemplate db;
    private final AccessService access;
    private final UnipileAccountService accounts;
    private final UnipileManualPublishService publisher;
    private final GroupSheetQuickPlanController planner;
    private final GoogleSheetsSyncService sync;
    private final GroupWritebackTargetService writeback;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "group-sheet-auto");
        t.setDaemon(true);
        return t;
    });
    private static final String ACTIVE = "('QUEUED','RUNNING')";

    public GroupSheetAutoRunner(JdbcTemplate db, AccessService access, UnipileAccountService accounts,
                                UnipileManualPublishService publisher, GroupSheetQuickPlanController planner, GoogleSheetsSyncService sync,
                                GroupWritebackTargetService writeback, PlatformTransactionManager tm,
                                @Value("${app.group.sheet-auto.enabled:false}") boolean enabled,
                                @Value("${app.group.writeback.enabled:false}") boolean writebackEnabled) {
        this.db = db;
        this.access = access;
        this.accounts = accounts;
        this.publisher = publisher;
        this.planner = planner;
        this.sync = sync;
        this.writeback = writeback;
        this.tx = new TransactionTemplate(tm);
        // Keep the legacy constructor parameter for compatibility; it controls a separate worker.
        // Sheet automation is enabled independently of the legacy Group writeback worker.
        this.enabled = enabled;
    }

    public record State(String state, String message, boolean automaticPublishing) {
    }

    private record Run(UUID connection, UUID workspace, UUID group, UUID actor, UUID generation, String url,
                       String account, String state) {
    }

    private record Task(UUID id, UUID post, OffsetDateTime at, String state, String link, String sheetHash,
                        String payloadHash, OffsetDateTime originalAt) {
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    private boolean exists(String sql, Object... args) {
        return Boolean.TRUE.equals(db.queryForObject(sql, Boolean.class, args));
    }

    public State status(UUID w, UUID c, UUID g) {
        var rows = db.query("SELECT state,message FROM group_sheet_auto_runs WHERE workspace_id=? AND connection_id=? AND facebook_group_id=?",
                (rs, n) -> new State(rs.getString(1), rs.getString(2), enabled && "RUNNING".equals(rs.getString(1))), w, c, g);
        if (rows.isEmpty())
            return new State("IDLE", enabled ? "Chưa kích hoạt đăng tự động." : "Worker Group chưa được bật trong cấu hình.", false);
        var s = rows.getFirst();
        if (Set.of("QUEUED", "RUNNING").contains(s.state())) {
            boolean transport = false;
            try {
                transport = enabled && publisher.config(w).enabled();
            } catch (ApiException ignored) {
            }
            if (!transport)
                return new State("PAUSED", "Cấu hình worker Group hoặc Unipile đang tắt/không đúng workspace.", false);
        }
        return s;
    }

    public void start(UUID w, UUID c, UUID g, String url) {
        access.admin(w);
        if (!enabled || !publisher.config(w).enabled())
            throw conflict("Bật app.group.sheet-auto.enabled và cấu hình Unipile manual transport hợp lệ trước.");
        var binding = writeback.get(w, c);
        if (binding.facebookGroupId() != null && !g.equals(binding.facebookGroupId()))
            throw conflict("Sheet đã gắn với Group khác.");
        try {
            int changed = db.update("""
                    INSERT INTO group_sheet_auto_runs(connection_id,workspace_id,facebook_group_id,actor_id,generation,sheet_url,state,message)
                    VALUES(?,?,?,?,?,?,'QUEUED','Đã nhận yêu cầu; đang chờ kiểm tra quyền và task.')
                    ON CONFLICT(connection_id) DO UPDATE SET actor_id=excluded.actor_id,generation=excluded.generation,
                        sheet_url=excluded.sheet_url,state='QUEUED',message=excluded.message,updated_at=now()
                    WHERE group_sheet_auto_runs.workspace_id=excluded.workspace_id
                      AND group_sheet_auto_runs.facebook_group_id=excluded.facebook_group_id
                      AND group_sheet_auto_runs.state NOT IN ('QUEUED','RUNNING')
                    """, c, w, g, access.userId(), UUID.randomUUID(), url);
            if (changed == 0 && !exists("SELECT EXISTS(SELECT 1 FROM group_sheet_auto_runs WHERE workspace_id=? AND connection_id=? AND facebook_group_id=?)", w, c, g))
                throw conflict("Sheet đã có đích tự động khác.");
        } catch (DataIntegrityViolationException e) {
            throw conflict("Group đã gắn với một Sheet automation khác; không tự chuyển đích.");
        }
    }

    public void pause(UUID w, UUID c, UUID g) {
        access.admin(w);
        db.update("UPDATE group_sheet_auto_runs SET state='PAUSED',message='Đã dừng nhận task mới; bài đang gửi có thể hoàn tất.',updated_at=now() WHERE workspace_id=? AND connection_id=? AND facebook_group_id=? AND state IN " + ACTIVE, w, c, g);
    }

    @Scheduled(initialDelay = 8000, fixedDelay = 5000)
    public void tick() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if (!enabled || !busy.compareAndSet(false, true)) return;
            try {
                io.submit(() -> {
                    try (var taskLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
                        if (taskLease == null) return;
                        cycle();
                    } finally {
                        busy.set(false);
                    }
                });
            } catch (RejectedExecutionException e) {
                busy.set(false);
            }
        }
    }

    @PreDestroy
    public void close() {
        io.shutdownNow();
    }

    private void cycle() {
        // A dedicated connection owns a transaction-level advisory lock; rollback releases it even on exception.
        try (var conn = Objects.requireNonNull(db.getDataSource()).getConnection()) {
            boolean oldAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (var stmt = conn.prepareStatement("SELECT pg_try_advisory_xact_lock(830154374::bigint)"); var rs = stmt.executeQuery()) {
                    if (!rs.next() || !rs.getBoolean(1)) return;
                }
                var runs = db.query("SELECT connection_id,workspace_id,facebook_group_id,actor_id,generation,sheet_url,account_id,state FROM group_sheet_auto_runs WHERE state IN " + ACTIVE + " ORDER BY updated_at,connection_id LIMIT 1",
                        (rs, n) -> new Run(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getString(6), rs.getString(7), rs.getString(8)));
                if (!runs.isEmpty()) process(runs.getFirst());
            } finally {
                conn.rollback();
                conn.setAutoCommit(oldAuto);
            }
        } catch (Exception e) {
            LoggerFactory.getLogger(getClass()).warn("Group Sheet worker cycle stopped", e);
        }
    }

    private boolean active(Run r) {
        return exists("SELECT EXISTS(SELECT 1 FROM group_sheet_auto_runs WHERE connection_id=? AND generation=? AND state IN " + ACTIVE + ")", r.connection(), r.generation());
    }

    private void update(Run r, String state, String message) {
        db.update("UPDATE group_sheet_auto_runs SET state=?,message=?,updated_at=now() WHERE connection_id=? AND generation=? AND state IN " + ACTIVE, state, message, r.connection(), r.generation());
    }

    private void process(Run r) {
        var old = SecurityContextHolder.getContext();
        try {
            var ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(new UsernamePasswordAuthenticationToken(r.actor().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
            SecurityContextHolder.setContext(ctx);
            access.admin(r.workspace());
            if (!publisher.config(r.workspace()).enabled())
                throw conflict("Unipile transport không còn được bật hoặc không đúng workspace.");
            if (!active(r)) return;
            String account = r.account();
            if (account == null) {
                account = selectAccount(r);
                int changed = db.update("UPDATE group_sheet_auto_runs SET account_id=? WHERE connection_id=? AND generation=? AND account_id IS NULL AND state IN " + ACTIVE, account, r.connection(), r.generation());
                if (changed != 1) return;
            }
            final String chosen = account;
            if (accounts.list(r.workspace()).stream().noneMatch(a -> a.id().equals(chosen) && "running".equals(a.status()) && !a.locked() && !a.paused()))
                throw conflict("Tài khoản Unipile đã gắn không còn sẵn sàng; không đổi tài khoản tự động.");
            var current = items(r);
            Long enrolled = db.queryForObject("SELECT COUNT(*) FROM group_sheet_auto_items WHERE connection_id=?", Long.class, r.connection());
            if (enrolled == null || enrolled != current.size())
                throw conflict("Task đã đổi Group/workspace; cần đối soát.");
            long reviewCount = 0;
            for (var item : current) {
                // Only terminal, durably recorded ambiguous sends may be quarantined.
                // A new ambiguous outcome still stops the run in send(); explicit start is required.
                if ("NEEDS_REVIEW".equals(item.state()) && item.link() == null && exists("""
                        SELECT EXISTS(SELECT 1 FROM group_dispatch_inbox i JOIN group_dispatch_outbox o ON o.event_id=i.event_id AND o.task_id=i.task_id
                        WHERE i.task_id=? AND i.state='NEEDS_REVIEW' AND i.completed_at IS NOT NULL AND o.state='DIRECT_RESERVED')
                        """, item.id())) {
                    if (!Objects.equals(item.at(), item.originalAt()))
                        throw conflict("Lịch task cần đối soát đã thay đổi: " + item.id());
                    reviewCount++;
                    continue;
                }
                if (!Set.of("PENDING", "READY", "PROCESSING", "PUBLISHED").contains(item.state()) || ("PUBLISHED".equals(item.state()) && (item.link() == null || item.link().isBlank())))
                    throw conflict("Có task lỗi/cần đối soát hoặc thiếu permalink; không tự gửi lại: " + item.id());
                if (!"PUBLISHED".equals(item.state()) && !Objects.equals(item.at(), item.originalAt()))
                    throw conflict("Lịch task đã thay đổi; cần đối soát: " + item.id());
            }
            if (current.stream().anyMatch(t -> "PROCESSING".equals(t.state()))) {
                update(r, "RUNNING", "Đang chờ kết quả task đã gửi; không gửi lại.");
                return;
            }
            var pending = current.stream().filter(t -> Set.of("PENDING", "READY").contains(t.state())).toList();
            if (pending.isEmpty()) {
                if (reviewCount > 0) {
                    update(r, "FAILED", "Đã xử lý hết task đủ điều kiện trong đợt; còn " + reviewCount + " task cần đối soát. Không tự gửi lại hoặc mở đợt mới.");
                    return;
                }
                prepareBatch(r, chosen);
                return;
            }
            if (pending.size() > 100) throw conflict("Đợt có quá 100 task; cần đối soát.");
            var bound = writeback.get(r.workspace(), r.connection());
            if (!bound.enabled() || !r.group().equals(bound.facebookGroupId()))
                throw conflict("Liên kết ghi cột L bị tắt hoặc thay đổi.");
            update(r, "RUNNING", "Đang chạy theo lịch; còn " + pending.size() + " task trong đợt; cách ly " + reviewCount + " task cần đối soát.");
            var due = pending.stream().filter(t -> !t.at().isAfter(OffsetDateTime.now())).findFirst();
            if (due.isEmpty() || !active(r) || !slotAvailable(r, chosen)) return;
            send(r, chosen, due.get());
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("Group Sheet run stopped {}", r.connection(), e);
            update(r, "FAILED", e instanceof ApiException ? e.getMessage() : "Group automation gặp lỗi; xem log Backend. Không tự gửi lại task.");
        } finally {
            SecurityContextHolder.setContext(old);
        }
    }

    private String selectAccount(Run r) {
        var eligible = new ArrayList<String>();
        for (var a : accounts.sync(r.workspace())) {
            if (!"running".equals(a.status()) || a.locked() || a.paused()) continue;
            var group = accounts.checkGroup(r.workspace(), r.group(), a.id());
            if (group.eligible() && group.admin()) eligible.add(a.id());
        }
        if (eligible.size() != 1)
            throw conflict("Cần đúng một tài khoản Unipile đang hoạt động và có quyền admin Group (tìm thấy " + eligible.size() + "). Nếu nhiều tài khoản, cần xác định tài khoản được cấp quyền riêng cho workspace/group; không tự chọn ngẫu nhiên.");
        return eligible.getFirst();
    }

    private List<Task> items(Run r) {
        return db.query("""
                SELECT t.id,t.post_id,t.scheduled_at,t.status,t.published_url,i.sheet_hash,i.payload_hash,i.scheduled_at
                  FROM group_sheet_auto_items i JOIN group_publishing_tasks t ON t.id=i.task_id
                  JOIN posts p ON p.id=t.post_id AND p.workspace_id=?
                 WHERE i.connection_id=? AND t.facebook_group_id=? ORDER BY t.scheduled_at,t.id
                """, GroupSheetAutoRunner::task, r.workspace(), r.connection(), r.group());
    }

    private static Task task(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Task(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, OffsetDateTime.class), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getObject(8, OffsetDateTime.class));
    }

    private List<Task> unassigned(Run r) {
        return db.query("""
                SELECT t.id,t.post_id,t.scheduled_at,t.status,t.published_url,NULL::text,NULL::text,NULL::timestamptz
                  FROM group_publishing_tasks t JOIN posts p ON p.id=t.post_id AND p.workspace_id=?
                 WHERE t.facebook_group_id=? AND t.status NOT IN ('PUBLISHED','FAILED','CANCELLED')
                   AND NOT EXISTS(SELECT 1 FROM group_sheet_auto_items i WHERE i.task_id=t.id)
                   AND EXISTS(SELECT 1 FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                       JOIN excel_import_rows er ON er.import_id=e.id AND er.post_id=p.id
                       WHERE l.connection_id=? AND l.workspace_id=p.workspace_id AND l.enabled=TRUE)
                ORDER BY t.scheduled_at NULLS FIRST,t.id
                """, GroupSheetAutoRunner::task, r.workspace(), r.group(), r.connection());
    }

    // Only quarantine never-dispatched PENDING tasks with a known unsupported media set.
    // Leave the source Post, Sheet, and task unchanged; re-evaluate on an explicit restart.
    private record Selection(List<Task> tasks, int skipped) {
    }

    private Selection selectMediaEligible(Run r, List<Task> candidates) {
        var accepted = new ArrayList<Task>();
        int skipped = 0;
        for (var t : candidates) {
            var c = payload(r, t.id());
            if ("PENDING".equals(t.state()) && "PENDING".equals(c.status())
                    && Set.of("MIXED_OR_MULTIPLE_VIDEO", "UNSUPPORTED_MEDIA_TYPE", "INVALID_MEDIA_URL").contains(c.diagnosis())
                    && accounts.binding(r.workspace(), t.id()) == null
                    && !exists("SELECT EXISTS(SELECT 1 FROM group_dispatch_outbox WHERE task_id=?)", t.id())) {
                skipped++;
                continue;
            }
            accepted.add(t);
        }
        return new Selection(List.copyOf(accepted), skipped);
    }

    private void prepareBatch(Run r, String account) {
        if (!active(r)) return;
        var permission = accounts.checkGroup(r.workspace(), r.group(), account);
        if (!permission.admin() || !permission.eligible()) throw conflict("Không xác nhận được quyền quản trị Group.");
        if (!"SYNCED".equals(sync.syncNow(r.workspace(), r.connection()).status()))
            throw conflict("Không đọc được Sheet mới nhất.");
        tx.executeWithoutResult(s -> {
            // Pause/start cannot change generation while planning and enrollment commit together.
            var locked = db.query("SELECT generation FROM group_sheet_auto_runs WHERE connection_id=? AND generation=? AND state IN " + ACTIVE + " FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), r.connection(), r.generation());
            if (locked.size() != 1) return;
            db.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?),hashtext(?))", (rs, n) -> rs.getObject(1), r.workspace().toString(), r.group().toString());
            var selection = selectMediaEligible(r, unassigned(r));
            var tasks = selection.tasks();
            int skipped = selection.skipped();
            if (tasks.isEmpty()) {
                var start = OffsetDateTime.now(ZoneOffset.ofHours(7)).plusMinutes(15).withSecond(0).withNano(0);
                var request = new GroupSheetQuickPlanController.Request(r.url(), start, null, false, r.connection(), r.group(), 5, 10, true, true);
                var preview = planner.preview(r.workspace(), request);
                if (preview.readyToCreate() == 0) {
                    update(r, preview.blocked() > 0 || skipped > 0 ? "FAILED" : "COMPLETED", "Không còn task mới đủ điều kiện. Task bỏ qua do media: " + skipped + "; dòng bị chặn: " + preview.blocked() + "; đã có task: " + preview.existing() + ". Giữ nguyên task PENDING bị bỏ qua; không đồng nghĩa tất cả bài đã đăng.");
                    return;
                }
                var result = planner.confirm(r.workspace(), new GroupSheetQuickPlanController.Request(r.url(), start, preview.previewToken(), true, r.connection(), r.group(), 5, 10, true, true));
                if (result.created() != preview.readyToCreate() || result.created() > 100)
                    throw conflict("Số task không khớp preview; rollback.");
                selection = selectMediaEligible(r, unassigned(r));
                tasks = selection.tasks();
                skipped = selection.skipped();
                if (tasks.size() != result.created()) throw conflict("Task ngoài đợt vừa tạo; rollback.");
            }
            if (tasks.size() > 100 || tasks.stream().anyMatch(t -> !"PENDING".equals(t.state()) || t.at() == null))
                throw conflict("Đợt hiện tại không phải tối đa 100 task PENDING có lịch; không tự nhận task đã duyệt/gửi từ luồng khác.");
            var ids = tasks.stream().map(Task::post).collect(java.util.stream.Collectors.toSet());
            var sheet = planner.autoRows(r.workspace(), r.url(), r.connection(), r.group(), ids);
            for (var t : tasks) {
                var c = payload(r, t.id());
                var row = sheet.get(t.post());
                if (!"PENDING".equals(c.status()) || !(c.eligibleText() || c.eligibleMedia()))
                    throw conflict("Task " + t.id() + " không đủ điều kiện Unipile: " + c.diagnosis() + " (giữ nguyên dữ liệu, nhiều ảnh hợp lệ hoặc 1 MP4 riêng lẻ).");
                if (row == null || t.at().isBefore(row.earliest()) || accounts.binding(r.workspace(), t.id()) != null || exists("SELECT EXISTS(SELECT 1 FROM group_dispatch_outbox WHERE task_id=?)", t.id()))
                    throw conflict("Task đã gắn tài khoản/đã gửi hoặc lệch ngày F: " + t.id());
                db.update("INSERT INTO group_sheet_auto_items(task_id,connection_id,sheet_hash,payload_hash,scheduled_at) VALUES(?,?,?,?,?)", t.id(), r.connection(), row.hash(), c.sha256(), t.at());
            }
            writeback.save(r.workspace(), new GroupWritebackTargetService.Selection(r.connection(), r.group(), true));
            update(r, "RUNNING", "Đã xác nhận quyền Group và đăng ký " + tasks.size() + " task; bỏ qua " + skipped + " task media không hỗ trợ (giữ PENDING); chờ lịch đăng.");
        });
    }

    private UnipilePilotPayload.Candidate payload(Run r, UUID task) {
        var rows = UnipilePilotPayload.load(db, r.workspace(), r.group(), task);
        if (rows.size() != 1) throw conflict("Task không thuộc Group/workspace đã cấp phép.");
        return rows.getFirst();
    }

    /**
     * Match the provider media combination policy; retain the download byte budget.
     */
    public static boolean supportedMedia(JdbcTemplate db, UUID post) {
        var media = db.query("SELECT media_type,COALESCE(NULLIF(btrim(public_url),''),source_url) FROM post_media WHERE post_id=? ORDER BY display_order,id", (rs, n) -> new UnipilePilotPayload.MediaRef(rs.getString(1), rs.getString(2)), post);
        return (media.size() <= 1 || media.stream().allMatch(m -> "IMAGE".equals(m.type()))) && media.stream().allMatch(m -> UnipileMediaResolver.allowedReference(m.url(), m.type()));
    }

    private boolean slotAvailable(Run r, String account) {
        if (exists("SELECT EXISTS(SELECT 1 FROM group_publishing_tasks WHERE status='PROCESSING')")) return false;
        if (exists("SELECT EXISTS(SELECT 1 FROM group_dispatch_outbox WHERE state='DIRECT_RESERVED' AND created_at>now()-interval '60 seconds')"))
            return false;
        // Check actual publication times as well as planned times, including catch-up after downtime.
        return !exists("""
                SELECT EXISTS(SELECT 1 FROM group_publishing_tasks t LEFT JOIN group_unipile_task_accounts a ON a.task_id=t.id
                  WHERE (t.facebook_group_id=? OR (a.workspace_id=? AND a.account_id=?))
                    AND ((t.status='PUBLISHED' AND t.published_at>now()-interval '5 minutes')
                      OR (t.status='NEEDS_REVIEW' AND EXISTS(SELECT 1 FROM group_dispatch_inbox i WHERE i.task_id=t.id AND COALESCE(i.completed_at,i.started_at)>now()-interval '5 minutes'))))
                """, r.group(), r.workspace(), account)
                && Objects.requireNonNull(db.queryForObject("""
                SELECT COUNT(*) FROM group_publishing_tasks t WHERE t.facebook_group_id=? AND ((t.status='PUBLISHED' AND (t.published_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date)
                  OR (t.status='NEEDS_REVIEW' AND EXISTS(SELECT 1 FROM group_dispatch_inbox i WHERE i.task_id=t.id AND (COALESCE(i.completed_at,i.started_at) AT TIME ZONE 'Asia/Ho_Chi_Minh')::date=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date)))
                """, Long.class, r.group())) < 10;
    }

    private void send(Run r, String account, Task t) {
        if (!active(r)) return;
        var row = planner.autoRows(r.workspace(), r.url(), r.connection(), r.group(), Set.of(t.post())).get(t.post());
        if (row == null || !row.hash().equals(t.sheetHash()) || t.at().isBefore(row.earliest()))
            throw conflict("Sheet B/D/E/F/L hoặc Group thay đổi; cần đối soát task " + t.id());
        var c = payload(r, t.id());
        if (!c.due() || !(c.eligibleText() || c.eligibleMedia()) || !c.sha256().equals(t.payloadHash()))
            throw conflict("Nội dung/media/phê duyệt của task thay đổi: " + t.id());
        var permission = accounts.checkGroup(r.workspace(), r.group(), account);
        if (!permission.admin() || !permission.eligible()) throw conflict("Không xác nhận được quyền quản trị Group.");
        if (!active(r)) return;
        tx.executeWithoutResult(s -> {
            var locked = db.query("SELECT generation FROM group_sheet_auto_runs WHERE connection_id=? AND generation=? AND state IN " + ACTIVE + " FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), r.connection(), r.generation());
            if (locked.size() != 1) return;
            var fresh = payload(r, t.id());
            if (!fresh.sha256().equals(t.payloadHash()) || !fresh.due() || !(fresh.eligibleText() || fresh.eligibleMedia()))
                throw conflict("Task thay đổi trước khi duyệt.");
            if ("PENDING".equals(fresh.status())) {
                if (db.update("UPDATE group_publishing_tasks SET status='READY' WHERE id=? AND facebook_group_id=? AND status='PENDING' AND scheduled_at=? AND NOT EXISTS(SELECT 1 FROM group_dispatch_outbox WHERE task_id=?)", t.id(), r.group(), t.at(), t.id()) != 1)
                    throw conflict("Task đã đổi trạng thái/lịch.");
                accounts.bind(r.workspace(), r.group(), t.id(), account, t.payloadHash());
            } else if (!"READY".equals(fresh.status())) throw conflict("Task đã đổi trạng thái.");
            var bound = accounts.binding(r.workspace(), t.id());
            if (bound == null || !account.equals(bound.accountId()) || !t.payloadHash().equals(bound.hash()))
                throw conflict("Tài khoản/snapshot task không khớp.");
        });
        if (!active(r)) return;
        // Existing transport performs a durable outbox/inbox reservation before any remote POST.
        var result = publisher.publishAutoBound(r.workspace(), r.group(), t.id(), t.payloadHash(), account, new UnipileManualPublishService.AutoPermit(r.connection(), r.generation()));
        if (!"PUBLISHED".equals(result.status()) || result.permalink() == null || result.permalink().isBlank())
            throw conflict("Kết quả gửi cần đối soát (" + result.resultCode() + "); không tự gửi lại.");
        update(r, "RUNNING", "Đã xác nhận một bài Group. Link sẽ được worker ghi về cột L.");
    }
}
