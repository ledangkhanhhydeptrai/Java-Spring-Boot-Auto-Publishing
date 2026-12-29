package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.implement.ExcelThreadsBridgeService;
import com.socialhub.googlesheets.service.ConfirmedLinkSyncService;
import com.socialhub.googlesheets.service.GoogleSheetsSyncService;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Opt-in, scoped scheduler for previously linked, approved posts. No global publisher activation.
 */
@Service
public class ThreadsSheetAutoService {
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int LIMIT = 100;
    private static final int MAX_CONSECUTIVE_CONTAINER_FAILURES = 3;
    // Only errors explicitly classified by the scoped publisher, with no evidence of publication.
    // Keep all other FAILED/NEEDS_REVIEW jobs as hard blockers.
    private static final String SAFE_FAILED_SQL = """
            (j.status='FAILED' AND starts_with(coalesce(j.last_error,''), 'THREADS_PRE_PUBLISH_TRANSIENT: ')
              AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
              AND j.processing_started_at IS NOT NULL AND j.locked_until IS NULL
              AND j.next_retry_at IS NULL AND EXISTS (SELECT 1 FROM publishing_attempts pa
                WHERE pa.publishing_job_id=j.id AND pa.attempt_number=j.attempt_count AND pa.status='FAILED'))
            """;
    // Existing local planning cap; never increase the configured cap or provider limits.
    @Value("${app.threads.multi-plan.max-per-24-hours:50}")
    private int planningCeiling = 50;
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsSyncService sync;
    private final ConfirmedLinkSyncService links;
    private final ExcelThreadsBridgeService bridge;
    private final ThreadsPublishingService publisher;
    private final ThreadsAppAvailability availability;
    private final TransactionTemplate tx;
    private final boolean configured;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");

    public ThreadsSheetAutoService(JdbcTemplate db, AccessService access, GoogleSheetsSyncService sync,
                                   ConfirmedLinkSyncService links, ExcelThreadsBridgeService bridge, ThreadsPublishingService publisher,
                                   TransactionTemplate tx, ThreadsAppAvailability availability,
                                   @Value("${app.threads.sheet-auto.enabled:false}") boolean enabled,
                                   @Value("${app.runtime.role:api}") String role,
                                   @Value("${app.threads.publisher-enabled:false}") boolean global,
                                   @Value("${app.threads.manual-publishing-enabled:false}") boolean manual,
                                   @Value("${app.threads.sheet-pilot.enabled:false}") boolean pilot,
                                   @Value("${app.threads.auto-planner.enabled:false}") boolean planner,
                                   @Value("${app.automation.live.enabled:false}") boolean live,
                                   @Value("${APP_EXCEL_ORCHESTRATOR_WORKER_ENABLED:false}") boolean orchestrator) {
        this.db = db;
        this.access = access;
        this.sync = sync;
        this.links = links;
        this.bridge = bridge;
        this.publisher = publisher;
        this.availability = availability;
        this.tx = tx;
        this.configured = enabled && "api".equalsIgnoreCase(role) && !global && !manual && !pilot && !planner && !live && !orchestrator;
    }

    public record Target(UUID id, String name) {
    }

    public record Status(String state, String message, boolean enabled, UUID runId, UUID accountId,
                         int scanned, int skipped, long created, long pending, long processing, long published,
                         long permalinkSaved, long review, List<AccountStatus> accountRuns,
                         boolean workerConfigured, String serverTime, String nextEligibleAt,
                         String lastPublishedAt, long sourceWritebackSaved) {
    }

    public record AccountStatus(UUID runId, UUID accountId, String name, String state, String message,
                                int scanned, int skipped, long created, long pending, long processing,
                                long published, long permalinkSaved, long review, String nextEligibleAt,
                                String lastPublishedAt, long sourceWritebackSaved) {
    }

    private record Run(UUID id, UUID workspace, UUID connection, UUID account, UUID actor, String state) {
    }

    private record Candidate(UUID post, UUID imported, int row, String content, String hash, String mediaHash,
                             String date, LocalDate importedDate, LocalTime time,
                             UUID existingJob, OffsetDateTime existingSchedule) {
    }

    private record ExistingPending(UUID id, boolean pristine) {
    }

    private record Due(UUID job, UUID imported, int row, String content, String hash, String mediaHash) {
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    private UUID resolve(UUID w, String url) {
        if (url == null || url.length() > 2048) throw conflict("Dán link Google Sheets có gid.");
        var m = URL.matcher(url.trim());
        var g = GID.matcher(url.trim());
        if (!m.matches() || !g.find()) throw conflict("Dán link Google Sheets có gid.");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw conflict("gid không nhất quán.");
        var ids = db.query("SELECT id FROM google_sheet_connections WHERE workspace_id=? AND spreadsheet_id=? AND tab_gid=? ORDER BY threads_isolated DESC LIMIT 1", (r, n) -> r.getObject(1, UUID.class), w, m.group(1), gid);
        if (ids.size() != 1) throw conflict("Tab chưa có kết nối duy nhất. Cần import và liên kết Sheet trước.");
        return ids.getFirst();
    }

    public record AutoSource(String spreadsheetUrl, boolean active) {}
    private record AutoSourceRow(UUID connectionId, String spreadsheetUrl, boolean active) {}

    /**
     * Read-only discovery of existing runs. The workspace authorization is identical
     * to auto-status. Never starts, pauses, schedules or modifies a run.
     */
    public List<AutoSource> autoSources(UUID w) {
        access.admin(w);
        var rows = db.query("""
                SELECT c.id, c.spreadsheet_id, c.tab_gid,
                       bool_or(r.state IN ('QUEUED','PREPARING','RUNNING')) AS active,
                       max(r.updated_at) AS latest
                FROM threads_sheet_auto_runs r
                JOIN google_sheet_connections c ON c.id=r.connection_id
                    AND c.workspace_id=r.workspace_id
                WHERE r.workspace_id=?
                GROUP BY c.id,c.spreadsheet_id,c.tab_gid
                ORDER BY active DESC,latest DESC,c.id
                """, (rs,n) -> new AutoSourceRow(rs.getObject(1, UUID.class),
                    "https://docs.google.com/spreadsheets/d/" + rs.getString(2)
                        + "/edit#gid=" + rs.getString(3), rs.getBoolean(4)), w);
        var sources = new ArrayList<AutoSource>();
        for (var row : rows) {
            // The existing status/pause endpoints resolve by URL. Do not offer
            // a link if that URL would resolve to a different connection.
            if (!row.connectionId().equals(resolve(w, row.spreadsheetUrl()))) {
                if (row.active())
                    throw conflict("Có đợt Threads đang chạy liên kết với Tab không còn khớp. Cần đối soát kết nối Sheet.");
                continue; // A historical run superseded by the current connection.
            }
            sources.add(new AutoSource(row.spreadsheetUrl(), row.active()));
        }
        return List.copyOf(sources);
    }

    public List<Target> accounts(UUID w) {
        access.admin(w);
        return db.query("SELECT a.id,a.display_name FROM social_accounts a WHERE a.workspace_id=? AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now() AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')) ORDER BY a.display_name,a.id", (r, n) -> new Target(r.getObject(1, UUID.class), r.getString(2)), w).stream().filter(a->availability.eligibleForAllocation(w,a.id())).toList();
    }

    private boolean exists(String sql, Object... args) {
        return Boolean.TRUE.equals(db.queryForObject(sql, Boolean.class, args));
    }

    private boolean independent(UUID w,UUID c) {
        return exists("SELECT EXISTS(SELECT 1 FROM google_sheet_connections WHERE workspace_id=? AND id=? AND threads_isolated)",w,c);
    }
    private boolean independentReady(UUID w,UUID c) {
        return exists("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections gc WHERE gc.workspace_id=? AND gc.id=?
                   AND gc.threads_isolated AND NOT gc.writeback_enabled AND gc.sync_status='SYNCED'
                   AND EXISTS(SELECT 1 FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                       JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id AND a.platform='THREADS'
                       WHERE l.connection_id=gc.id AND l.workspace_id=gc.workspace_id AND l.enabled))
                """,w,c);
    }

    public Status start(UUID w, String url, UUID account, boolean allAccounts) {
        access.admin(w);
        if (!configured) throw conflict("Threads Sheet worker chưa bật hoặc publisher Threads cũ còn bật.");
        if (allAccounts && account != null) throw conflict("Chọn tất cả hoặc một tài khoản, không chọn đồng thời.");
        UUID c = resolve(w, url);
        if (!(independent(w,c) ? independentReady(w,c) : links.status(w,c).canStart()))
            throw conflict("Tab chưa đồng bộ và liên kết import hợp lệ, hoặc chế độ ghi kết quả chưa sẵn sàng.");
        UUID actor = access.userId();
        tx.executeWithoutResult(t -> {
            // Serialize starts across workspace aliases before acquiring a workspace lock.
            db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (rs,n)->1,
                    "threads-sheet-auto-start-identity");
            lockWorkspace(w);
            var choices = accounts(w);
            var selected = allAccounts ? choices : choices.stream()
                    .filter(a -> account == null ? choices.size() == 1 : account.equals(a.id())).toList();
            if (selected.isEmpty()) throw conflict("Không có tài khoản Threads đủ điều kiện.");
            int accepted = 0;
            for (var target : selected) {
                if (otherActiveIdentity(w, c, target.id())) {
                    if (!allAccounts) throw conflict("Tài khoản Threads thực tế đã có Auto Run đang hoạt động. Tạm dừng run đó trước.");
                    continue;
                }
                db.update("""
                        INSERT INTO threads_sheet_auto_runs(workspace_id,connection_id,account_id,actor_id,state,message)
                        VALUES (?,?,?,?,'QUEUED','Đã nhận yêu cầu')
                        ON CONFLICT (workspace_id,connection_id,account_id) DO UPDATE
                        SET actor_id=EXCLUDED.actor_id,state='QUEUED',message='Đã nhận yêu cầu; kiểm tra job đã lưu',updated_at=now()
                        WHERE threads_sheet_auto_runs.state IN ('PAUSED','FAILED','COMPLETED')
                        """, w, c, target.id(), actor);
                accepted++;
            }
            if (accepted == 0) throw conflict("Tất cả tài khoản đủ điều kiện đang chạy tab khác.");
        });
        return status(w, url);
    }

    private boolean otherActiveIdentity(UUID w, UUID c, UUID account) {
        return exists("""
                SELECT EXISTS(SELECT 1 FROM social_accounts target
                  JOIN social_accounts alias ON alias.platform=target.platform
                    AND alias.external_account_id=target.external_account_id
                  JOIN threads_sheet_auto_runs rr ON rr.account_id=alias.id AND rr.workspace_id=alias.workspace_id
                  WHERE target.id=? AND target.workspace_id=? AND target.platform='THREADS'
                    AND (rr.account_id<>target.id OR rr.connection_id<>?)
                    AND rr.state IN ('QUEUED','PREPARING','RUNNING'))
                """,account,w,c);
    }

    private boolean otherAliasOutstanding(UUID w, UUID account) {
        return exists("""
                SELECT EXISTS(SELECT 1 FROM social_accounts target
                  JOIN social_accounts alias ON alias.platform=target.platform
                    AND alias.external_account_id=target.external_account_id AND alias.id<>target.id
                  JOIN publishing_jobs j ON j.social_account_id=alias.id
                  WHERE target.id=? AND target.workspace_id=? AND target.platform='THREADS'
                    AND j.status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW'))
                """,account,w);
    }

    private boolean rollingLimitReached(Run r) {
        // Count attempts (not just success), plus confirmed publications without a recent attempt.
        // All local records of the same external identity share this conservative local cap.
        Long recent = db.queryForObject("""
                WITH jobs AS MATERIALIZED (
                  SELECT j.id,j.status,j.published_at FROM social_accounts target
                  JOIN social_accounts alias ON alias.platform=target.platform
                    AND alias.external_account_id=target.external_account_id
                  JOIN publishing_jobs j ON j.social_account_id=alias.id
                  WHERE target.id=? AND target.workspace_id=? AND target.platform='THREADS'
                ), attempts AS MATERIALIZED (
                  SELECT pa.publishing_job_id FROM publishing_attempts pa JOIN jobs j ON j.id=pa.publishing_job_id
                  WHERE pa.started_at>now()-interval '24 hours'
                )
                SELECT (SELECT count(*) FROM attempts) +
                       (SELECT count(*) FROM jobs j WHERE j.status='PUBLISHED'
                          AND j.published_at>now()-interval '24 hours'
                          AND NOT EXISTS(SELECT 1 FROM attempts a WHERE a.publishing_job_id=j.id))
                """,Long.class,r.account(),r.workspace());
        return recent==null || recent>=Math.min(LIMIT,planningCeiling);
    }

    private void lockWorkspace(UUID w) {
        db.query("SELECT pg_advisory_xact_lock(hashtext(?))", (r, n) -> 1, "threads-sheet-auto:" + w);
    }

    private Run findRun(UUID id) {
        var list = db.query("SELECT id,workspace_id,connection_id,account_id,actor_id,state FROM threads_sheet_auto_runs WHERE id=? FOR UPDATE", ThreadsSheetAutoService::run, id);
        return list.isEmpty() ? null : list.getFirst();
    }

    private static Run run(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Run(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getObject(3, UUID.class), r.getObject(4, UUID.class), r.getObject(5, UUID.class), r.getString(6));
    }

    public Status status(UUID w, String url) {
        access.admin(w);
        UUID c = resolve(w, url);
        var rows = db.query("""
                SELECT r.id,r.account_id,a.display_name,r.state,r.message,r.scanned,r.skipped,count(j.id),
                  count(j.id) FILTER(WHERE j.status='PENDING'),count(j.id) FILTER(WHERE j.status='PROCESSING'),
                  count(j.id) FILTER(WHERE j.status='PUBLISHED'),count(j.id) FILTER(WHERE j.status='PUBLISHED' AND nullif(btrim(j.published_url),'') IS NOT NULL),
                  count(j.id) FILTER(WHERE j.status NOT IN ('PENDING','PROCESSING','PUBLISHED') OR (j.status='PROCESSING' AND (j.locked_until IS NULL OR j.locked_until<=now())) OR (j.status='PENDING' AND j.scheduled_at IS DISTINCT FROM m.scheduled_at) OR (j.status='PUBLISHED' AND nullif(btrim(j.published_url),'') IS NULL)) + coalesce(max(unmapped.total),0),
                  min(greatest(j.scheduled_at, pace.last_attempt + interval '5 minutes')) FILTER (
                    WHERE r.state='RUNNING' AND j.status='PENDING' AND j.scheduled_at IS NOT NULL),
                  max(j.published_at) FILTER (WHERE j.status='PUBLISHED'),
                  count(j.id) FILTER (WHERE j.status='PUBLISHED'
                    AND nullif(btrim(j.published_url),'') IS NOT NULL
                    AND EXISTS (SELECT 1 FROM google_sheet_writeback_audit wa
                      WHERE wa.connection_id=r.connection_id AND wa.source_row_number=m.source_row
                        AND wa.platform='THREADS' AND wa.external_post_id=j.external_post_id
                        AND wa.published_url=j.published_url))
                FROM threads_sheet_auto_runs r JOIN social_accounts a ON a.id=r.account_id AND a.workspace_id=r.workspace_id
                LEFT JOIN threads_sheet_auto_jobs m ON m.run_id=r.id LEFT JOIN publishing_jobs j ON j.id=m.job_id
                LEFT JOIN LATERAL (
                  SELECT max(pa.started_at) AS last_attempt
                  FROM social_accounts same_account
                  JOIN publishing_jobs prior_job ON prior_job.social_account_id=same_account.id
                  JOIN publishing_attempts pa ON pa.publishing_job_id=prior_job.id
                  WHERE same_account.platform=a.platform
                    AND same_account.external_account_id=a.external_account_id
                    AND pa.started_at>now()-interval '5 minutes'
                ) pace ON true
                LEFT JOIN LATERAL (
                  SELECT count(*) AS total FROM publishing_jobs uj JOIN posts up ON up.id=uj.post_id
                  WHERE uj.social_account_id=r.account_id AND up.workspace_id=r.workspace_id AND uj.status='PENDING'
                    AND NOT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs um WHERE um.job_id=uj.id)
                    AND EXISTS(SELECT 1 FROM excel_import_rows er JOIN google_sheet_import_links il ON il.import_id=er.import_id
                      JOIN excel_imports ei ON ei.id=il.import_id AND ei.workspace_id=il.workspace_id
                      WHERE er.post_id=up.id AND il.workspace_id=r.workspace_id AND il.connection_id=r.connection_id AND il.enabled)
                ) unmapped ON true
                WHERE r.workspace_id=? AND r.connection_id=?
                GROUP BY r.id,a.display_name,pace.last_attempt ORDER BY a.display_name,r.account_id
                """, (r, n) -> new AccountStatus(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3), r.getString(4), r.getString(5), r.getInt(6), r.getInt(7), r.getLong(8), r.getLong(9), r.getLong(10), r.getLong(11), r.getLong(12), r.getLong(13), isoInstant(r, 14), isoInstant(r, 15), r.getLong(16)), w, c);
        if (rows.isEmpty())
            return new Status("IDLE", "Chưa bắt đầu", false, null, null, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), configured, Instant.now().toString(), null, null, 0);
        String state = List.of("PREPARING", "QUEUED", "RUNNING", "FAILED", "PAUSED", "COMPLETED").stream()
                .filter(st -> rows.stream().anyMatch(x -> st.equals(x.state()))).findFirst().orElse("FAILED");
        int scanned = rows.stream().mapToInt(AccountStatus::scanned).max().orElse(0);
        long created = rows.stream().mapToLong(AccountStatus::created).sum();
        long pending = rows.stream().mapToLong(AccountStatus::pending).sum();
        long processing = rows.stream().mapToLong(AccountStatus::processing).sum();
        long published = rows.stream().mapToLong(AccountStatus::published).sum();
        long saved = rows.stream().mapToLong(AccountStatus::permalinkSaved).sum();
        long review = rows.stream().mapToLong(AccountStatus::review).sum();
        long failed = rows.stream().filter(x -> "FAILED".equals(x.state())).count();
        String message = rows.size() + " tài khoản có run; " + failed + " cần đối soát. Xem trạng thái từng tài khoản.";
        if (rows.size() == 1) message = rows.getFirst().message();
        return new Status(state, message, configured && Set.of("QUEUED", "PREPARING", "RUNNING").contains(state),
                rows.size() == 1 ? rows.getFirst().runId() : null, rows.size() == 1 ? rows.getFirst().accountId() : null,
                scanned, (int) Math.max(0, scanned - created), created, pending, processing, published, saved, review, List.copyOf(rows),
                configured, Instant.now().toString(),
                rows.stream().map(AccountStatus::nextEligibleAt).filter(Objects::nonNull)
                        .min(Comparator.comparing(Instant::parse)).orElse(null),
                rows.stream().map(AccountStatus::lastPublishedAt).filter(Objects::nonNull)
                        .max(Comparator.comparing(Instant::parse)).orElse(null),
                rows.stream().mapToLong(AccountStatus::sourceWritebackSaved).sum());
    }

    private static String isoInstant(java.sql.ResultSet rs, int column) throws java.sql.SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant().toString();
    }

    public Status pause(UUID w, String url) {
        access.admin(w);
        UUID c = resolve(w, url);
        db.update("UPDATE threads_sheet_auto_runs SET state='PAUSED',message='Đã dừng nhận job mới; bài đang gửi có thể hoàn tất.',updated_at=now() WHERE workspace_id=? AND connection_id=? AND state IN ('QUEUED','PREPARING','RUNNING')", w, c);
        return status(w, url);
    }

    @Scheduled(initialDelay = 8000, fixedDelay = 5000)
    public void tick() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if (!configured || !busy.compareAndSet(false, true)) return;
            try {
                executor.submit(() -> {
                    try (var taskLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
                        if (taskLease == null) return;
                        cycle();
                    } finally {
                        busy.set(false);
                    }
                });
            } catch (RejectedExecutionException ex) {
                busy.set(false);
            }
        }
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
    }

    private void cycle() {
        // A dedicated advisory lock serializes cycles across API instances.
        try (var connection = Objects.requireNonNull(db.getDataSource()).getConnection()) {
            try (var p = connection.prepareStatement("SELECT pg_try_advisory_lock(830154373)"); var r = p.executeQuery()) {
                if (!r.next() || !r.getBoolean(1)) return;
            }
            try {
                var tasks = db.query("SELECT id,workspace_id,connection_id,account_id,actor_id,state FROM threads_sheet_auto_runs WHERE state IN ('QUEUED','PREPARING','RUNNING') ORDER BY updated_at,id LIMIT 1", ThreadsSheetAutoService::run);
                if (!tasks.isEmpty()) process(tasks.getFirst());
            } finally {
                try (var p = connection.prepareStatement("SELECT pg_advisory_unlock(830154373)")) {
                    p.execute();
                }
            }
        } catch (Exception e) {
            LoggerFactory.getLogger(getClass()).warn("Threads Sheet cycle failed", e);
        }
    }

    private void update(Run r, String state, String message) {
        db.update("UPDATE threads_sheet_auto_runs SET state=?,message=?,updated_at=now() WHERE id=? AND state IN ('QUEUED','PREPARING','RUNNING')", state, message, r.id());
    }

    private void process(Run r) {
        var previous = SecurityContextHolder.getContext();
        try {
            String role = db.queryForObject("SELECT role FROM users WHERE id=?", String.class, r.actor());
            var ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(new UsernamePasswordAuthenticationToken(r.actor().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
            SecurityContextHolder.setContext(ctx);
            access.admin(r.workspace());
            if (accounts(r.workspace()).stream().noneMatch(a -> a.id().equals(r.account()))) {
                update(r,"PAUSED","Tài khoản Threads chưa được xác minh hoặc token không hợp lệ. Giữ nguyên job; kiểm tra tài khoản trước khi tiếp tục.");
                return;
            }
            if (otherActiveIdentity(r.workspace(),r.connection(),r.account())) {
                update(r,"PAUSED","Tài khoản Threads thực tế đã có Auto Run khác hoạt động; giữ nguyên job.");
                return;
            }
            // Do not hide errors in the status API; only known pre-publish transient
            // failures may be skipped for the remaining scheduled jobs in this run.
            if (exists("""
                    SELECT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id WHERE m.run_id=?
                    AND ((j.status NOT IN ('PENDING','PROCESSING','PUBLISHED') AND NOT %s)
                      OR (j.status='PENDING' AND j.scheduled_at IS DISTINCT FROM m.scheduled_at)
                      OR (j.status='PROCESSING' AND (j.locked_until IS NULL OR j.locked_until<=now()))))
                    """.formatted(SAFE_FAILED_SQL), r.id()))
                throw conflict("Có job lỗi hoặc chưa rõ kết quả. Đối soát trước; không tự gửi lại.");
            var missing = db.query("""
                    SELECT j.id FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id
                    WHERE m.run_id=? AND j.status='PUBLISHED' AND nullif(btrim(j.published_url),'') IS NULL
                    ORDER BY j.published_at,j.id LIMIT 1
                    """, (rs,n)->rs.getObject(1,UUID.class), r.id());
            if (!missing.isEmpty()) {
                UUID jobId=missing.getFirst();
                if (!publisher.recoverSheetPermalink(r.id(),r.workspace(),r.account(),jobId))
                    throw conflict("Bài đã đăng nhưng thiếu permalink. GET đối soát không thành công; không đăng lại.");
                if (!independent(r.workspace(),r.connection())) links.syncPublishedThreadsJob(jobId);
                return;
            }
            var recentFailures = db.query("""
                    SELECT %s AS safe_failed
                    FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id
                    WHERE m.run_id=? AND j.processing_started_at IS NOT NULL
                    ORDER BY j.processing_started_at DESC,j.id DESC LIMIT ?
                    """.formatted(SAFE_FAILED_SQL), (rs,n)->rs.getBoolean(1), r.id(), MAX_CONSECUTIVE_CONTAINER_FAILURES);
            if (recentFailures.size()==MAX_CONSECUTIVE_CONTAINER_FAILURES && recentFailures.stream().allMatch(Boolean.TRUE::equals))
                throw conflict("3 job liên tiếp lỗi tạo container trước khi publish. Dừng run để kiểm tra Meta/media; không tự gửi lại.");
            boolean isolated=independent(r.workspace(),r.connection());
            if (isolated && !independentReady(r.workspace(),r.connection())) throw conflict("Independent Sheet link not ready");
            if (exists("SELECT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id WHERE m.run_id=? AND j.status IN ('PENDING','PROCESSING'))", r.id())) {
                if (!isolated && !links.status(r.workspace(), r.connection()).enabled())
                    throw conflict("Đồng bộ link đang tắt hoặc cần đối soát.");
                update(r, "RUNNING", "Đã lập lịch; chờ giờ đăng Threads.");
                var due = db.query("""
                        SELECT j.id,m.import_id,m.source_row,m.content,m.row_hash,m.media_hash FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id
                        WHERE m.run_id=? AND j.status='PENDING' AND j.scheduled_at<=now() ORDER BY j.scheduled_at,j.id LIMIT 1
                        """, (rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4), rs.getString(5), rs.getString(6)), r.id());
                if (due.isEmpty()) return;
                if (rollingLimitReached(r)) {
                    update(r,"RUNNING","Đã đạt giới hạn cục bộ trong 24 giờ của tài khoản Threads thực tế; giữ nguyên lịch và chờ đủ điều kiện.");
                    return;
                }
                // Overdue jobs must not be sent back-to-back after a pause or restart.
                // This is an additional pacing check; the atomic admission guard remains authoritative.
                if (exists("""
                        SELECT EXISTS (
                            SELECT 1 FROM social_accounts target
                            JOIN social_accounts a ON a.platform=target.platform
                                AND a.external_account_id=target.external_account_id
                            JOIN publishing_jobs j ON j.social_account_id=a.id
                            JOIN publishing_attempts pa ON pa.publishing_job_id=j.id
                            WHERE target.id=? AND target.workspace_id=? AND target.platform='THREADS'
                              AND pa.started_at>clock_timestamp()-interval '5 minutes'
                        )
                        """, r.account(), r.workspace())) {
                    update(r, "RUNNING", "Đang chờ khoảng cách an toàn giữa hai lượt gửi Threads.");
                    return;
                }
                refresh(r);
                Due d = due.getFirst();
                ThreadsPublishingController.Result result;
                try {
                    result = publisher.publishScheduledSheet(d.job(), new ThreadsPublishingService.SheetSnapshot(d.imported(), r.connection(), d.row(), d.hash(), r.account(), d.content(), d.mediaHash()), r.id());
                } catch (ApiException ex) {
                    // The claim transaction rolls back on this exact local admission denial,
                    // before an attempt is recorded or any Threads publish request is sent.
                    if (ex.status == HttpStatus.CONFLICT && ThreadsAppAvailability.HOLD.equals(ex.getMessage())) {
                        update(r, "RUNNING", "App Threads đang chờ xác minh kỹ thuật; giữ nguyên lịch và job, không chuyển tài khoản.");
                        return;
                    }
                    if (ex.status == HttpStatus.CONFLICT && "Threads admission blocked: COOLDOWN".equals(ex.getMessage())) {
                        update(r, "RUNNING", "Đang chờ hết COOLDOWN; không gửi lại bài đã đăng.");
                        return;
                    }
                    throw ex;
                }
                if ("FAILED".equals(result.status()) && exists("""
                        SELECT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id
                        WHERE m.run_id=? AND j.id=? AND %s)
                        """.formatted(SAFE_FAILED_SQL), r.id(), d.job())) {
                    update(r,"RUNNING","Một job lỗi container trước khi publish. Giữ FAILED, không gửi lại; kiểm tra ngưỡng lỗi trước job tiếp theo.");
                    return;
                }
                if (!"PUBLISHED".equals(result.status()))
                    throw conflict("Kết quả gửi Threads cần đối soát; không tự gửi lại.");
                if (result.publishedUrl() == null || result.publishedUrl().isBlank()) {
                    update(r,"RUNNING","Bài đã đăng; sẽ đối soát permalink bằng GET trước job tiếp theo.");
                    return;
                }
                if (!isolated) links.syncPublishedThreadsJob(d.job());
                return;
            }
            if (exists("""
                    SELECT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs m JOIN publishing_jobs j ON j.id=m.job_id
                    WHERE m.run_id=? AND %s)
                    """.formatted(SAFE_FAILED_SQL), r.id()))
                throw conflict("Đã hết job đang chờ nhưng còn job lỗi container. Đối soát trước khi lập đợt mới; không gửi lại tự động.");
            update(r, "PREPARING", "Đang đọc Sheet và kiểm tra Post đã liên kết.");
            int scanned = refresh(r);
            tx.executeWithoutResult(t -> prepare(r, scanned));
        } catch (RuntimeException ex) {
            LoggerFactory.getLogger(getClass()).warn("Threads Sheet run stopped {}", r.id(), ex);
            update(r, "FAILED", ex instanceof ApiException ? ex.getMessage() : "Xử lý thất bại; xem log Threads Sheet. Job đã lưu không bị xóa.");
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private int refresh(Run r) {
        var s = sync.syncNow(r.workspace(), r.connection());
        if (!"SYNCED".equals(s.status())) throw conflict("Không đọc được Sheet mới nhất.");
        return s.readRows();
    }

    private void prepare(Run r, int scanned) {
        lockWorkspace(r.workspace());
        var current = findRun(r.id());
        if (current == null || !"PREPARING".equals(current.state())) return;
        // A user explicitly started this account and Sheet. Adopt only existing, pristine
        // jobs linked to this exact source; never move jobs, alter their schedule or retry them.
        // The cycle holds the existing cross-instance advisory lock; the row locks below
        // additionally serialize adoption against publishing claims.
        var existing = db.query("""
                SELECT j.id,(j.attempt_count=0 AND j.scheduled_at IS NOT NULL
                    AND j.processing_started_at IS NULL AND j.locked_until IS NULL
                    AND j.next_retry_at IS NULL AND j.last_error IS NULL AND j.external_post_id IS NULL
                    AND j.published_at IS NULL AND j.published_url IS NULL
                    AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)
                    AND NOT EXISTS(SELECT 1 FROM publishing_reviews pr WHERE pr.publishing_job_id=j.id)
                    AND NOT EXISTS(SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)) IS TRUE AS pristine
                FROM publishing_jobs j JOIN posts p ON p.id=j.post_id AND p.workspace_id=?
                WHERE j.social_account_id=? AND j.status='PENDING'
                  AND NOT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs m WHERE m.job_id=j.id)
                  AND EXISTS(SELECT 1 FROM excel_import_rows er
                    JOIN google_sheet_import_links l ON l.import_id=er.import_id
                    JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    WHERE er.post_id=p.id AND l.workspace_id=p.workspace_id
                      AND l.connection_id=? AND l.enabled)
                ORDER BY j.id FOR UPDATE OF j
                """, (rs,n)->new ExistingPending(rs.getObject(1,UUID.class),rs.getBoolean(2)), r.workspace(), r.account(), r.connection());
        // Only use exact, unique, approved Post matches. H must be blank; D/E and F must match stored data.
        var candidates = db.query("""
                WITH linked AS (
                  SELECT p.id AS post_id,p.content,e.id AS import_id,r.source_publish_date,e.publish_time,r.processing_status,p.status,p.approval_status,
                    count(*) OVER(PARTITION BY p.content) AS matches
                  FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                  JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                  WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                ), sheet AS (
                  SELECT s.*,count(*) OVER(PARTITION BY content) AS matches FROM google_sheet_staged_rows s WHERE connection_id=? AND present_in_sheet
                ), same_tab AS (
                  SELECT other.id FROM google_sheet_connections target
                  JOIN google_sheet_connections other ON other.spreadsheet_id=target.spreadsheet_id AND other.tab_gid=target.tab_gid
                  WHERE target.id=?
                ), reserved AS (
                  -- Both mapped jobs and pre-existing jobs linked through imports reserve
                  -- their content on this physical tab, even across separate workspaces.
                  SELECT m.job_id,m.source_row,m.content FROM threads_sheet_auto_jobs m
                  JOIN threads_sheet_auto_runs rr ON rr.id=m.run_id
                  JOIN same_tab st ON st.id=rr.connection_id
                  UNION
                  SELECT j.id,NULL::integer,p.content FROM same_tab st
                  JOIN google_sheet_import_links il ON il.connection_id=st.id AND il.enabled
                  JOIN excel_imports ei ON ei.id=il.import_id AND ei.workspace_id=il.workspace_id
                  JOIN excel_import_rows er ON er.import_id=ei.id
                  JOIN posts p ON p.id=er.post_id AND p.workspace_id=ei.workspace_id
                  JOIN publishing_jobs j ON j.post_id=p.id
                  JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=p.workspace_id AND a.platform='THREADS'
                )
                SELECT l.post_id,l.import_id,s.source_row_number,s.content,s.row_hash,
                  coalesce((SELECT string_agg(m.id::text||':'||m.media_type||':'||m.public_url,chr(10) ORDER BY m.display_order,m.id) FROM post_media m WHERE m.post_id=l.post_id),''),
                  s.source_publish_date,l.source_publish_date,l.publish_time,own.id,own.scheduled_at
                FROM sheet s JOIN linked l ON s.content=l.content AND l.matches=1 AND s.matches=1
                JOIN google_sheet_connections gc ON gc.id=s.connection_id
                LEFT JOIN publishing_jobs own ON own.post_id=l.post_id AND own.social_account_id=?
                WHERE (gc.threads_isolated OR s.publish_eligible) AND coalesce(btrim(s.source_published_url),'')=''
                  AND char_length(s.content) BETWEEN 1 AND 500
                  AND (own.id IS NULL OR (own.status='PENDING' AND own.attempt_count=0
                       AND own.scheduled_at IS NOT NULL AND own.processing_started_at IS NULL
                       AND own.locked_until IS NULL AND own.next_retry_at IS NULL
                       AND own.last_error IS NULL AND own.external_post_id IS NULL
                       AND own.published_at IS NULL AND own.published_url IS NULL
                       AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=own.id)
                       AND NOT EXISTS(SELECT 1 FROM publishing_reviews pr WHERE pr.publishing_job_id=own.id)
                       AND NOT EXISTS(SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=own.id)
                       AND NOT EXISTS(SELECT 1 FROM threads_sheet_auto_jobs mm WHERE mm.job_id=own.id)))
                  AND l.approval_status='APPROVED' AND l.status IN ('READY','SCHEDULED') AND coalesce(l.processing_status,'') NOT LIKE 'SKIPPED_%'
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id JOIN posts p ON p.id=j.post_id WHERE p.workspace_id=? AND p.content=s.content AND a.platform='THREADS' AND j.id IS DISTINCT FROM own.id)
                  AND NOT EXISTS(SELECT 1 FROM posts p WHERE p.workspace_id=? AND p.content=s.content AND p.id<>l.post_id
                      AND NOT (gc.threads_isolated AND public.sheet_post_exclusive_platform(p.id,p.workspace_id,'FACEBOOK_PAGE')))
                  AND NOT EXISTS(SELECT 1 FROM reserved z
                        WHERE (z.source_row=s.source_row_number OR z.content=s.content)
                          AND z.job_id IS DISTINCT FROM own.id)
                  AND public.drive_media_sheet_matches(l.post_id,ARRAY(SELECT btrim(replace(u.url,chr(13),'')) FROM unnest(string_to_array(concat_ws(chr(10),s.image_1,s.image_2),chr(10))) WITH ORDINALITY AS u(url,pos) WHERE nullif(btrim(replace(u.url,chr(13),'')),'') IS NOT NULL ORDER BY u.pos))
                  AND NOT EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=l.post_id AND (m.public_url IS NULL OR m.media_type IS NULL OR NOT ((m.media_type='IMAGE' AND m.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$') OR (m.media_type IN ('VIDEO','REEL') AND m.public_url ~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$'))))
                  AND (SELECT count(*) FROM post_media m WHERE m.post_id=l.post_id)<=20
                  AND (NOT EXISTS(SELECT 1 FROM post_media m WHERE m.post_id=l.post_id AND m.media_type IN ('VIDEO','REEL')) OR (SELECT count(*) FROM post_media m WHERE m.post_id=l.post_id)=1)
                ORDER BY s.source_row_number
                """, (rs, n) -> new Candidate(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getObject(8, LocalDate.class), rs.getObject(9, LocalTime.class), rs.getObject(10, UUID.class), rs.getObject(11, OffsetDateTime.class)), r.workspace(), r.connection(), r.connection(), r.connection(), r.account(), r.workspace(), r.workspace());
        var valid = candidates.stream().filter(ThreadsSheetAutoService::dateMatches).toList();
        if (!existing.isEmpty()) {
            var adopt = valid.stream().filter(c -> c.existingJob()!=null).toList();
            if (existing.size()>LIMIT || !validAdoptionSubset(existing, adopt))
                throw conflict("Có " + existing.size() + " job PENDING chưa có mapping; " + adopt.size()
                        + " job khớp nguồn. Cần đối soát các job còn lại; không tự gửi lại hoặc xóa job.");
            // Only a unique, pristine subset can be adopted. Unmatched rows remain untouched,
            // counted as review, never sent by this worker and never used to create replacement jobs.
            for (var c : adopt) {
                db.update("INSERT INTO threads_sheet_auto_jobs(job_id,run_id,import_id,source_row,row_hash,content,media_hash,scheduled_at) VALUES (?,?,?,?,?,?,?,?)",
                        c.existingJob(), r.id(), c.imported(), c.row(), c.hash(), c.content(), c.mediaHash(), c.existingSchedule());
            }
            db.update("UPDATE threads_sheet_auto_runs SET scanned=?,skipped=? WHERE id=?", scanned, Math.max(0,scanned-adopt.size()), r.id());
            if (!independent(r.workspace(),r.connection()) && !links.status(r.workspace(),r.connection()).enabled())
                links.set(r.workspace(),r.connection(),true);
            update(r,"RUNNING","Đã tiếp nhận " + adopt.size() + " job PENDING hợp lệ; "
                    + (existing.size()-adopt.size()) + " job chưa có mapping cần đối soát. Giữ nguyên lịch đăng.");
            return;
        }
        // Do not plan a fresh batch under another local alias with outstanding work.
        if (otherAliasOutstanding(r.workspace(),r.account()))
            throw conflict("Tài khoản Threads thực tế còn job ở một kết nối khác. Hoàn tất hoặc đối soát trước khi lập lịch mới.");
        // Never turn a previously scheduled row into a new job.
        valid = valid.stream().filter(c -> c.existingJob()==null).toList();
        // Rebalance only unassigned, eligible rows. Persisted jobs are never moved.
        var loads = db.query("""
                SELECT r.account_id,count(m.job_id) AS assigned_jobs
                FROM threads_sheet_auto_runs r JOIN social_accounts a ON a.id=r.account_id
                LEFT JOIN threads_sheet_auto_jobs m ON m.run_id=r.id
                WHERE r.workspace_id=? AND r.connection_id=? AND r.state IN ('QUEUED','PREPARING','RUNNING')
                  AND a.workspace_id=r.workspace_id AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now()
                  AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
                  AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                      AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                GROUP BY r.account_id ORDER BY r.account_id
                """, (rs, n) -> new AccountLoad(rs.getObject(1, UUID.class), rs.getLong(2)), r.workspace(), r.connection()).stream().filter(a->availability.eligibleForAllocation(r.workspace(),a.account())).toList();
        if (loads.stream().noneMatch(a -> a.account().equals(r.account())))
            throw conflict("Tài khoản không còn đủ điều kiện.");
        var owned = allocateFor(valid, loads, r.account());
        long previous = db.queryForObject("SELECT count(*) FROM threads_sheet_auto_jobs WHERE run_id=?", Long.class, r.id());
        int skipped = (int) Math.max(0, scanned - valid.size() - previous);
        db.update("UPDATE threads_sheet_auto_runs SET scanned=?,skipped=? WHERE id=?", scanned, skipped, r.id());
        if (owned.isEmpty()) {
            update(r, valid.isEmpty() && previous == 0 && loads.size() == 1 ? "FAILED" : "COMPLETED", "Không còn dòng mới đủ điều kiện. Đã đọc " + scanned + ", job đã tạo " + previous + ", dòng chưa chọn " + skipped + ". Kiểm tra liên kết, duyệt, ngày F, media, H và job đã có.");
            return;
        }
        var selected = owned.stream().limit(LIMIT).toList();
        var ids = selected.stream().map(Candidate::imported).distinct().sorted().toList();
        Set<UUID> allowed = new HashSet<>();
        selected.forEach(x -> allowed.add(x.post()));
        // Planner requires a start strictly more than five minutes ahead, including confirmation.
        var start = ZonedDateTime.now(VN).plusMinutes(6).withNano(0);
        var request = new ExcelThreadsBridgeService.MultiRequest(ids, r.account(), start.toLocalDate(), start.toLocalTime(), 5, Math.min(LIMIT,planningCeiling), true, false, null);
        var preview = bridge.planScoped(r.workspace(), request, allowed);
        if (preview.eligible() == 0)
            throw conflict("Không có lịch hợp lệ trong đợt: " + preview.rows().stream().filter(x -> "BLOCKED".equals(x.action())).limit(3).map(x -> x.note()).toList());
        var confirmed = bridge.planScoped(r.workspace(), new ExcelThreadsBridgeService.MultiRequest(ids, r.account(), start.toLocalDate(), start.toLocalTime(), 5, Math.min(LIMIT,planningCeiling), false, true, preview.previewToken()), allowed);
        if (confirmed.created() != preview.eligible() || confirmed.created() > LIMIT)
            throw conflict("Kết quả tạo job không khớp preview; rollback.");
        Map<UUID, Candidate> byPost = new HashMap<>();
        selected.forEach(x -> byPost.put(x.post(), x));
        for (var row : confirmed.rows())
            if ("JOB_CREATED".equals(row.action())) {
                var c = Objects.requireNonNull(byPost.get(row.postId()));
                UUID job = db.queryForObject("SELECT id FROM publishing_jobs WHERE post_id=? AND social_account_id=?", UUID.class, c.post(), r.account());
                db.update("INSERT INTO threads_sheet_auto_jobs(job_id,run_id,import_id,source_row,row_hash,content,media_hash,scheduled_at) VALUES (?,?,?,?,?,?,?,?)", job, r.id(), c.imported(), c.row(), c.hash(), c.content(), c.mediaHash(), row.scheduledAt());
            }
        if (!independent(r.workspace(),r.connection()) && !links.status(r.workspace(), r.connection()).enabled()) links.set(r.workspace(), r.connection(), true);
        update(r, "RUNNING", "Đã tạo " + confirmed.created() + " job trong đợt; " + confirmed.blocked() + " dòng bị chặn lịch. Worker chỉ gửi job của tab này khi đến giờ.");
    }

    // Read-only diagnostics scoped to the current connection/workspace.
    // Counts are not eligibility promises: all existing publishing gates remain in force.
    public record Readiness(long linkedPosts, long draft, long approvedReady, long notApproved,
                            long dateMismatch, long stagedRows, boolean workerConfigured, String summary) {}

    // Does not sync, approve, create jobs or publish. Uses the latest persisted Sheet snapshot.
    public Readiness preflight(UUID workspaceId, String url) {
        access.admin(workspaceId);
        return readiness(workspaceId, resolve(workspaceId, url));
    }

    private Readiness readiness(UUID workspaceId, UUID connectionId) {
        var counts = db.query("""
                SELECT count(DISTINCT p.id),
                       count(DISTINCT p.id) FILTER (WHERE p.status='DRAFT'),
                       count(DISTINCT p.id) FILTER (WHERE p.status IN ('READY','SCHEDULED')
                           AND p.approval_status='APPROVED'),
                       count(DISTINCT p.id) FILTER (WHERE p.approval_status IS DISTINCT FROM 'APPROVED')
                FROM google_sheet_import_links l
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN excel_import_rows er ON er.import_id=e.id
                JOIN posts p ON p.id=er.post_id AND p.workspace_id=e.workspace_id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                """, (rs, i) -> new long[]{rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4)},
                workspaceId, connectionId).getFirst();
        var pairs = db.query("""
                SELECT DISTINCT p.id,s.source_publish_date,er.source_publish_date,e.publish_time
                FROM google_sheet_import_links l
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN excel_import_rows er ON er.import_id=e.id
                JOIN posts p ON p.id=er.post_id AND p.workspace_id=e.workspace_id
                JOIN google_sheet_staged_rows s ON s.connection_id=l.connection_id
                    AND s.present_in_sheet AND s.content=p.content
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                """, (rs, i) -> new DateCheck(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, LocalDate.class), rs.getObject(4, LocalTime.class)),
                workspaceId, connectionId);
        long mismatched = pairs.stream().filter(p -> !dateMatches(p.sheetDate(), p.importedDate(), p.time()))
                .map(DateCheck::post).distinct().count();
        Long stagedRows = db.queryForObject("""
                SELECT count(*) FROM google_sheet_staged_rows
                WHERE connection_id=? AND present_in_sheet
                """, Long.class, connectionId);
        String summary = "Post liên kết: " + counts[0] + "; DRAFT: " + counts[1]
                + "; READY/SCHEDULED + APPROVED: " + counts[2] + "; chưa APPROVED: " + counts[3]
                + "; Post có ngày F không khớp hoặc thiếu: " + mismatched + ".";
        return new Readiness(counts[0], counts[1], counts[2], counts[3], mismatched,
                Objects.requireNonNull(stagedRows), configured, summary);
    }

    private record DateCheck(UUID post, String sheetDate, LocalDate importedDate, LocalTime time) {}

    private record AccountLoad(UUID account, long existing) {
    }

    private record AllocationSlot(UUID account, long existing, int planned) {
    }

    /**
     * Assign eligible candidates in source order to the least-loaded participating account.
     * The caller holds the workspace transaction lock; only its selected rows are persisted.
     * Other proposed assignments are recalculated from committed jobs on the next prepare.
     */
    private static List<Candidate> allocateFor(List<Candidate> valid, List<AccountLoad> loads, UUID account) {
        var queue = new PriorityQueue<AllocationSlot>(Comparator
                .comparingLong((AllocationSlot a) -> a.existing() + a.planned())
                .thenComparing(AllocationSlot::account));
        for (var load : loads) queue.add(new AllocationSlot(load.account(), load.existing(), 0));
        var selected = new ArrayList<Candidate>();
        for (var candidate : valid) {
            if (queue.isEmpty()) break;
            var slot = queue.remove();
            if (slot.account().equals(account)) selected.add(candidate);
            if (slot.planned() + 1 < LIMIT)
                queue.add(new AllocationSlot(slot.account(), slot.existing(), slot.planned() + 1));
        }
        return List.copyOf(selected);
    }

    // An unambiguous nonempty subset of the locked pristine jobs; never permit foreign jobs.
    private static boolean validAdoptionSubset(List<ExistingPending> expected, List<Candidate> candidates) {
        if (candidates.isEmpty() || candidates.size()>expected.size() || expected.size()>LIMIT) return false;
        Set<UUID> allowed=new HashSet<>();
        for (var job : expected)
            if (!job.pristine() || !allowed.add(job.id())) return false;
        Set<UUID> jobs=new HashSet<>();
        Set<Integer> rows=new HashSet<>();
        for (var c : candidates) {
            if (c.existingJob()==null || c.existingSchedule()==null || !allowed.contains(c.existingJob())
                    || !jobs.add(c.existingJob()) || !rows.add(c.row())) return false;
        }
        return true;
    }

    private static boolean dateMatches(Candidate c) {
        return dateMatches(c.date(), c.importedDate(), c.time());
    }

    private static boolean dateMatches(String date, LocalDate importedDate, LocalTime time) {
        if (importedDate == null || time == null || date == null) return false;
        String[] parts = date.trim().split("[ T]", 2);
        for (String format : List.of("d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd"))
            try {
                LocalDate d = LocalDate.parse(parts[0], DateTimeFormatter.ofPattern(format).withResolverStyle(ResolverStyle.STRICT));
                if (!d.equals(importedDate)) return false;
                return parts.length == 1 || LocalTime.parse(parts[1], DateTimeFormatter.ofPattern("H:mm[:ss]").withResolverStyle(ResolverStyle.STRICT)).equals(time);
            } catch (DateTimeException ignored) {
            }
        return false;
    }
}
