package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.service.implement.ExpiredExcelAllocation;
import com.socialhub.publishingjob.bulk.service.FanpageSheetRunScope;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Recovery of untouched, unlinked Fanpage Sheet jobs. Never publishes or creates jobs. */
@Service
public class FanpagePendingJobRecoveryService {
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int LIMIT = 10000;
    private final JdbcTemplate db;
    private final AccessService access;
    private final LocalTime dailyStart;
    private final String scopeWorkspace;
    private final String scopePage;
    private final boolean enabled;

    public FanpagePendingJobRecoveryService(JdbcTemplate db, AccessService access,
            @Value("${app.facebook.sheet-run.enabled:false}") boolean enabled,
            @Value("${app.facebook.sheet-run.test-publish-time:09:00}") String dailyStart,
            @Value("${app.facebook.sheet-run.workspace-id:}") String scopeWorkspace,
            @Value("${FACEBOOK_LIVE_ALLOWED_PAGE_ID:}") String scopePage) {
        this.db = db;
        this.access = access;
        this.enabled = enabled;
        this.dailyStart = LocalTime.parse(dailyStart);
        this.scopeWorkspace = scopeWorkspace;
        this.scopePage = scopePage;
    }

    public record Result(UUID connectionId, int existing, int bound, int rescheduled) {}
    private record Job(UUID id, UUID post, UUID row, UUID account, String page,
                       int sourceRow, UUID binding, Instant scheduled, LocalDate sourceDate,
                       LocalTime sourceTime, String reason) {}
    private record Slot(UUID id, Instant at) {}
    private record Change(Job job, UUID binding, Instant at, String marker) {}

    private static ApiException blocked(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    /** Caller must hold the PREPARING auto-start task row in its transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result recover(UUID workspace, String spreadsheetId, String gid) {
        return recoverInternal(workspace, spreadsheetId, gid, null);
    }

    /** Resolve a paused, unfinished run from the exact workspace and tab; never trust a config ID. */
    public boolean hasPausedPendingRun(UUID workspace, String spreadsheetId, String gid, UUID run) {
        access.admin(workspace);
        if (run == null) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM fanpage_pilot_control g
                  JOIN facebook_bulk_runs br ON br.id=g.run_id AND br.workspace_id=g.workspace_id
                  JOIN google_sheet_connections c ON c.id=g.connection_id AND c.workspace_id=g.workspace_id
                  WHERE g.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=? AND g.run_id=?
                    AND NOT g.enabled AND br.status='RUNNING'
                    AND EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                      WHERE b.bulk_run_id=br.id AND j.status='PENDING'))
                """, Boolean.class, workspace, spreadsheetId, gid, run));
    }

    /** Called under the locked PREPARING auto-start row, in the same transaction as resume. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result repackPausedRun(UUID workspace, String spreadsheetId, String gid, UUID run) {
        if (!hasPausedPendingRun(workspace, spreadsheetId, gid, run))
            throw blocked("Không có đợt PENDING đã tạm dừng của đúng tab.");
        return recoverInternal(workspace, spreadsheetId, gid, run);
    }

    private Result recoverInternal(UUID workspace, String spreadsheetId, String gid, UUID pausedRun) {
        access.admin(workspace);
        if (!enabled)
            throw blocked("Cấu hình khôi phục Fanpage không hợp lệ.");
        FanpageSheetRunScope.lock(db);

        var connections = db.query("""
                SELECT g.id FROM google_sheet_connections g
                WHERE g.workspace_id=? AND g.spreadsheet_id=? AND g.tab_gid=? AND NOT g.threads_isolated
                  AND EXISTS (SELECT 1 FROM google_sheet_import_links l
                    WHERE l.connection_id=g.id AND l.workspace_id=g.workspace_id AND l.enabled)
                FOR UPDATE OF g
                """, (r,n) -> r.getObject(1, UUID.class), workspace, spreadsheetId, gid);
        if (connections.isEmpty()) {
            if (pausedRun != null) throw blocked("Không tìm thấy kết nối nguồn của đợt cần xếp lại.");
            return new Result(null, 0, 0, 0);
        }
        if (connections.size()!=1) throw blocked("Ánh xạ tab Sheet không duy nhất.");
        UUID connection = connections.getFirst();
        var policy = FanpageSchedulePolicy.read(db, workspace, connection);
        var targetScope = FanpageSheetRunScope.forConnection(db, scopeWorkspace, scopePage, workspace, connection);
        if (FanpageSheetRunScope.conflicts(db,workspace,connection,pausedRun,targetScope))
            throw blocked("Tab hoặc Fanpage đang thuộc đợt LIVE khác.");

        if (pausedRun != null) {
            var locked = db.query("""
                    SELECT br.id FROM facebook_bulk_runs br JOIN fanpage_pilot_control g ON g.run_id=br.id
                    WHERE br.id=? AND br.workspace_id=? AND g.workspace_id=br.workspace_id
                      AND g.connection_id=? AND NOT g.enabled AND br.status='RUNNING'
                    FOR UPDATE OF br,g
                    """, (r,n) -> r.getObject(1, UUID.class), pausedRun, workspace, connection);
            if (locked.size()!=1) throw blocked("Đợt cần xếp lại chưa được tạm dừng hoặc không đúng Sheet.");
            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b
                        LEFT JOIN publishing_jobs j ON j.id=b.publishing_job_id
                        WHERE b.bulk_run_id=? AND (j.id IS NULL OR j.status NOT IN ('PENDING','PUBLISHED','CANCELLED')))
                    """, Boolean.class, pausedRun)))
                throw blocked("Đợt có job đang gửi hoặc cần đối soát; không xếp lại.");
        }
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_import_links l
                    JOIN excel_import_rows r ON r.import_id=l.import_id
                    JOIN publishing_jobs j ON j.post_id=r.post_id
                    JOIN social_accounts a ON a.id=j.social_account_id
                    JOIN facebook_bulk_run_jobs b ON b.publishing_job_id=j.id
                    WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                      AND a.platform='FACEBOOK_PAGE' AND j.status NOT IN ('PUBLISHED','CANCELLED')
                      AND (CAST(? AS uuid) IS NULL OR b.bulk_run_id<>CAST(? AS uuid)))
                """, Boolean.class, workspace, connection, pausedRun, pausedRun)))
            throw blocked("Tab có job thuộc Bulk Run chưa kết thúc; cần đối soát đợt trước.");

        // Count all pending jobs from this tab, including ones that may fail eligibility.
        // Never silently drop an ineligible pending job and create replacements.
        var ids = db.query("""
                SELECT DISTINCT j.id FROM google_sheet_import_links l
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN excel_import_rows r ON r.import_id=e.id
                JOIN publishing_jobs j ON j.post_id=r.post_id AND j.social_account_id=e.social_account_id
                JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=l.workspace_id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                  AND a.platform='FACEBOOK_PAGE' AND j.status='PENDING'
                  AND NOT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id
                      AND b.bulk_run_id IS DISTINCT FROM CAST(? AS uuid))
                ORDER BY j.id
                """, (r,n) -> r.getObject(1, UUID.class), workspace, connection, pausedRun);
        if (pausedRun != null && !ids.containsAll(db.query("""
                SELECT j.id FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                WHERE b.bulk_run_id=? AND j.status='PENDING'
                """, (r,n)->r.getObject(1,UUID.class),pausedRun)))
            throw blocked("Đợt cũ có job mất ánh xạ Sheet; không bổ sung.");
        if (ids.isEmpty()) {
            if (pausedRun != null) throw blocked("Đợt không còn job PENDING để xếp lại.");
            return new Result(connection, 0, 0, 0);
        }
        if (ids.size()>LIMIT) throw blocked("Có hơn 10000 job cũ; cần đối soát trước khi mở đợt.");
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections
                    WHERE id=? AND workspace_id=? AND sync_status='SYNCED' AND writeback_enabled)
                """, Boolean.class, connection, workspace)))
            throw blocked("Sheet chưa đồng bộ hoặc chưa cấp quyền writeback.");
        var scope = FanpageSheetRunScope.forConnection(db, scopeWorkspace, scopePage, workspace, connection);
        if (scope==null || !workspace.equals(scope.workspace())
                || (pausedRun != null && !FanpageSheetRunScope.runInScope(db, scope, pausedRun)))
            throw blocked("Chưa xác định được phạm vi Fanpage của tab.");

        // Lock accounts in stable order, like the existing account-serialized planner.
        var accounts = db.query("""
                SELECT a.id FROM social_accounts a WHERE a.workspace_id=? AND EXISTS (
                    SELECT 1 FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id
                    WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                      AND e.workspace_id=l.workspace_id AND e.social_account_id=a.id)
                ORDER BY a.id FOR UPDATE OF a
                """, (r,n) -> r.getObject(1, UUID.class), workspace, workspace, connection);

        var jobs = db.query("""
                SELECT j.id, p.id AS post_id, r.id AS row_id, a.id AS account_id,
                    a.external_account_id, m.sheet_row_number AS source_row_number, j.facebook_connection_id,
                    j.scheduled_at, r.source_publish_date, e.publish_time, r.reason
                FROM google_sheet_import_links l
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN excel_import_rows r ON r.import_id=e.id
                JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                JOIN publishing_jobs j ON j.post_id=p.id AND j.social_account_id=e.social_account_id
                JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=p.workspace_id
                JOIN google_sheet_resolved_rows m ON m.connection_id=l.connection_id AND m.workspace_id=l.workspace_id AND m.import_id=r.import_id AND m.excel_row_id=r.id
                WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
                  AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
                  AND p.status='SCHEDULED' AND p.approval_status='APPROVED'
                  AND NULLIF(BTRIM(p.content),'') IS NOT NULL
                  AND j.status='PENDING' AND j.attempt_count=0
                  AND j.scheduled_at IS NOT NULL AND p.scheduled_at=j.scheduled_at
                  AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
                  AND j.processing_started_at IS NULL AND j.locked_until IS NULL AND j.next_retry_at IS NULL
                  AND r.processing_status='AUTO_SCHEDULED'
                  AND ((r.source_status='Chưa đăng' AND COALESCE(BTRIM(r.source_published_url),'')='')
                    OR (r.source_status IN ('Chưa đăng','Đã đăng') AND BTRIM(r.source_published_url) ~ '^https://(www[.])?threads[.](com|net)/[^[:space:]]+$'))
                  AND r.source_publish_date IS NOT NULL AND e.publish_time IS NOT NULL
                  AND m.sheet_row_number BETWEEN 2 AND 10001
                  AND NOT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id
                      AND b.bulk_run_id IS DISTINCT FROM CAST(? AS uuid))
                  AND NOT EXISTS (SELECT 1 FROM campaign_jobs c WHERE c.publishing_job_id=j.id)
                  AND NOT EXISTS (SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)
                  AND NOT EXISTS (SELECT 1 FROM facebook_photo_upload_progress x WHERE x.publishing_job_id=j.id)
                  AND NOT EXISTS (SELECT 1 FROM facebook_feed_publish_progress x WHERE x.publishing_job_id=j.id)
                  AND NOT EXISTS (SELECT 1 FROM facebook_reel_publications x WHERE x.publishing_job_id=j.id)
                  AND NOT EXISTS (SELECT 1 FROM post_media m WHERE m.post_id=p.id
                      AND (m.media_type IS NULL OR m.media_type NOT IN ('IMAGE','VIDEO','REEL') OR NULLIF(BTRIM(m.public_url),'') IS NULL))
                ORDER BY j.id FOR UPDATE OF j,p,r,e,l
                """, (r,n) -> new Job(r.getObject("id",UUID.class), r.getObject("post_id",UUID.class),
                r.getObject("row_id",UUID.class), r.getObject("account_id",UUID.class), r.getString("external_account_id"),
                r.getInt("source_row_number"), r.getObject("facebook_connection_id",UUID.class),
                r.getObject("scheduled_at",OffsetDateTime.class).toInstant(),
                r.getObject("source_publish_date",LocalDate.class), r.getObject("publish_time",LocalTime.class),
                r.getString("reason")), workspace, connection, pausedRun);
        if (jobs.size()!=ids.size() || !new HashSet<>(ids).equals(new HashSet<>(jobs.stream().map(Job::id).toList()))
                || jobs.stream().map(Job::id).distinct().count()!=jobs.size()
                || jobs.stream().map(Job::post).distinct().count()!=jobs.size()
                || jobs.stream().map(Job::row).distinct().count()!=jobs.size()
                || jobs.stream().map(Job::sourceRow).distinct().count()!=jobs.size()
                || jobs.stream().anyMatch(j -> !accounts.contains(j.account()) || !scope.allows(j.page())))
            throw blocked("Có job cũ không đủ điều kiện hoặc ánh xạ nguồn không duy nhất; cần đối soát.");

        Instant now = Instant.now();
        Instant cutoff = now.plus(15, ChronoUnit.MINUTES);
        Instant horizon = now.plus(30, ChronoUnit.DAYS);
        Set<UUID> moving = new HashSet<>();
        for (Job j : jobs) {
            Instant original = ZonedDateTime.of(j.sourceDate(), j.sourceTime(), VN).toInstant();
            if (j.scheduled().isAfter(horizon)) throw blocked("Job vượt phạm vi lịch 30 ngày.");
            if (pausedRun == null && j.scheduled().isAfter(cutoff)) continue;
            if (original.isAfter(now)) {
                // Do not move an explicitly requested future source date.
                if (pausedRun != null && original.equals(j.scheduled()) && j.scheduled().isAfter(cutoff)
                        && (j.reason()==null || j.reason().isBlank())) continue;
                throw blocked("Dòng " + j.sourceRow() + ": lịch gốc chưa hết hạn; cần đối soát.");
            }
            // A prior allocation marker must match the exact old schedule, even if now expired.
            String expected = ExpiredExcelAllocation.marker(j.sourceDate(), j.sourceTime(), j.scheduled(), original);
            boolean originalSlot = original.equals(j.scheduled()) && (j.reason()==null || j.reason().isBlank());
            if (!originalSlot && (expected==null || !expected.equals(j.reason())))
                throw blocked("Dòng " + j.sourceRow() + ": không xác minh được lịch cũ.");
            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM publishing_jobs WHERE post_id=? AND id<>?)
                    """, Boolean.class, j.post(), j.id())))
                throw blocked("Dòng " + j.sourceRow() + ": Post có job khác; không tự đổi lịch chung.");
            moving.add(j.id());
        }

        // Reserve existing slots (including actual publication times) before allocating replacements.
        Map<UUID, CalendarSlots> calendars = new HashMap<>();
        for (UUID account : jobs.stream().map(Job::account).distinct().sorted().toList()) {
            CalendarSlots calendar = new CalendarSlots();
            var slots = db.query("""
                    SELECT id, CASE WHEN status='PUBLISHED' THEN COALESCE(published_at,scheduled_at)
                                    ELSE scheduled_at END AS slot_at
                    FROM publishing_jobs WHERE social_account_id=? AND status<>'CANCELLED'
                    ORDER BY id FOR UPDATE
                    """, (r,n) -> {
                var at=r.getObject("slot_at",OffsetDateTime.class);
                return new Slot(r.getObject("id",UUID.class),at==null?null:at.toInstant());
            }, account);
            for (Slot s : slots) {
                if (s.at()!=null && !moving.contains(s.id())) calendar.reserve(s.at());
            }
            calendars.put(account, calendar);
        }

        List<Change> changes = new ArrayList<>();
        for (Job j : jobs.stream().sorted(Comparator.comparing(Job::scheduled).thenComparing(Job::id)).toList()) {
            Instant due = j.scheduled();
            String marker = j.reason();
            if (moving.contains(j.id())) {
                due = allocate(calendars.get(j.account()), now, horizon, pausedRun != null, policy);
                marker = ExpiredExcelAllocation.marker(j.sourceDate(), j.sourceTime(), due, now);
                if (marker==null) throw blocked("Không tạo được dấu vết phân bổ lịch hợp lệ.");
            }
            UUID binding = eligibleBinding(workspace, j, due);
            changes.add(new Change(j,binding,due,marker));
        }

        int bound=0, rescheduled=0;
        for (Change change : changes) {
            Job j=change.job();
            boolean move=moving.contains(j.id());
            if (j.binding()!=null && !move) continue;
            var due=change.at().atOffset(ZoneOffset.UTC);
            requireOne(db.update("""
                    UPDATE publishing_jobs SET facebook_connection_id=?, scheduled_at=?
                    WHERE id=? AND status='PENDING' AND attempt_count=0
                      AND facebook_connection_id IS NOT DISTINCT FROM CAST(? AS uuid)
                      AND scheduled_at=? AND external_post_id IS NULL AND published_at IS NULL
                      AND published_url IS NULL AND processing_started_at IS NULL AND locked_until IS NULL AND next_retry_at IS NULL
                    """, change.binding(), due, j.id(), j.binding(), j.scheduled().atOffset(ZoneOffset.UTC)));
            if (j.binding()==null) bound++;
            if (move) {
                requireOne(db.update("UPDATE posts SET scheduled_at=? WHERE id=? AND scheduled_at=? AND status='SCHEDULED' AND approval_status='APPROVED'",
                        due, j.post(), j.scheduled().atOffset(ZoneOffset.UTC)));
                requireOne(db.update("UPDATE excel_import_rows SET reason=? WHERE id=? AND processing_status='AUTO_SCHEDULED' AND reason IS NOT DISTINCT FROM CAST(? AS text)",
                        change.marker(), j.row(), j.reason()));
                rescheduled++;
            }
        }
        return new Result(connection, jobs.size(), bound, rescheduled);
    }

    private UUID eligibleBinding(UUID workspace, Job j, Instant due) {
        var eligible = db.query("""
                SELECT fc.id FROM facebook_page_connections fc
                WHERE fc.social_account_id=? AND fc.status='CONNECTED'
                  AND NULLIF(BTRIM(fc.access_token_encrypted),'') IS NOT NULL
                  AND (fc.token_expires_at IS NULL OR fc.token_expires_at>?)
                  AND (CAST(? AS uuid) IS NULL OR fc.id=CAST(? AS uuid))
                  AND NOT EXISTS (SELECT 1 FROM facebook_authorized_identities fi
                    WHERE fi.workspace_id=? AND fi.facebook_user_id=fc.facebook_user_id
                      AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR fi.token_expires_at<=?))
                ORDER BY fc.id FOR SHARE OF fc
                """, (r,n) -> r.getObject(1,UUID.class), j.account(), due.atOffset(ZoneOffset.UTC),
                j.binding(), j.binding(), workspace, due.atOffset(ZoneOffset.UTC));
        if (eligible.size()!=1) throw blocked("Dòng " + j.sourceRow() + ": cần đúng một Facebook Connection hợp lệ đến giờ đăng.");
        return eligible.getFirst();
    }

    private static void requireOne(int n) {
        if (n!=1) throw blocked("Dữ liệu job đã thay đổi; giao dịch khôi phục bị hủy.");
    }

    private static final class CalendarSlots {
        final NavigableSet<Instant> times = new TreeSet<>();
        final Map<LocalDate,Integer> count = new HashMap<>();
        void reserve(Instant at) {
            times.add(at);
            count.merge(at.atZone(VN).toLocalDate(),1,Integer::sum);
        }
    }

    private Instant allocate(CalendarSlots calendar, Instant now, Instant horizon, boolean fillEarliest, FanpageSchedulePolicy policy) {
        int interval = policy.intervalMinutes(), perDay = policy.maxPostsPerDay();
        Instant earliest = now.plus(21,ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES);
        // Append after existing future bookings rather than moving their dates.
        if (!fillEarliest && !calendar.times.isEmpty() && calendar.times.last().isAfter(earliest)) {
            Instant after=calendar.times.last().plus(interval,ChronoUnit.MINUTES);
            earliest=after.truncatedTo(ChronoUnit.MINUTES);
            if (earliest.isBefore(after)) earliest=earliest.plus(1,ChronoUnit.MINUTES);
        }
        long gap=interval*60L;
        for (LocalDate day=earliest.atZone(VN).toLocalDate(); !day.isAfter(horizon.atZone(VN).toLocalDate()); day=day.plusDays(1)) {
            if (calendar.count.getOrDefault(day,0)>=perDay) continue;
            Instant at=day.atTime(dailyStart).atZone(VN).toInstant();
            if (at.isBefore(earliest)) at=earliest;
            while (at.atZone(VN).toLocalDate().equals(day) && at.isBefore(horizon)) {
                Instant before=calendar.times.floor(at), after=calendar.times.ceiling(at);
                if ((before==null || Duration.between(before,at).getSeconds()>=gap)
                        && (after==null || Duration.between(at,after).getSeconds()>=gap)) {
                    calendar.reserve(at);
                    return at;
                }
                at=at.plus(1,ChronoUnit.MINUTES);
            }
        }
        throw blocked("Không còn lịch trống hợp lệ trong 30 ngày; không tạo job mới.");
    }
}
