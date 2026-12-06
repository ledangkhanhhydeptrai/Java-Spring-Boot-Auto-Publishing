package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.security.AccessService;
import com.socialhub.publishingjob.bulk.dto.CreateFacebookBulkRunRequest;
import com.socialhub.publishingjob.bulk.dto.FacebookBulkRunResponse;
import com.socialhub.publishingjob.bulk.service.FacebookBulkRunService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;
import java.text.Normalizer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.transaction.annotation.Transactional;
import com.socialhub.publishingjob.service.interfaces.PublishingJobService;
import com.socialhub.excelimport.service.implement.ExpiredExcelAllocation;

/**
 * Preview, explicit future schedule reconciliation and confirmed DRAFT creation. Never publishes.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/fanpage/sheet-audit")
public class FanpageSheetAuditController {
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsPreviewService sheets;
    private final PublishingJobService publishingJobs;
    private final FacebookBulkRunService bulkRuns;

    public FanpageSheetAuditController(JdbcTemplate db, AccessService access, GoogleSheetsPreviewService sheets, PublishingJobService publishingJobs, FacebookBulkRunService bulkRuns) {
        this.db = db;
        this.access = access;
        this.sheets = sheets;
        this.publishingJobs = publishingJobs;
        this.bulkRuns = bulkRuns;
    }

    public record Request(String spreadsheetUrl) {
    }

    record Connection(UUID id, String tab) {
    }

    record Job(UUID id, String content, String status, String approval, String postStatus, String accountStatus,
               boolean tokenValid, int attempts, boolean hasResult, Instant scheduled, boolean scheduleEditable) {
    }

    public record Detail(int row, String reason, String sheetDate, String jobDate) {
    }

    public record Candidate(int row, UUID jobId, String content, String sheetDate, String oldTime, String newTime,
                            boolean dateOnly, String previewToken) {
    }

    public record DraftRow(int row, UUID jobId, String content, String scheduledAt, List<String> media) {
    }

    public record DraftPlan(UUID connectionId, List<DraftRow> rows, String previewToken) {
    }

    public record Report(int total, Map<String, Integer> counts, List<Detail> examples, Candidate candidate,
                         DraftPlan draft) {
    }

    public record ApplyRequest(String spreadsheetUrl, String previewToken) {
    }

    public record ApplyResult(int row, String scheduledAt, String message) {
    }

    private record SheetRow(int row, String content, String date, String link, List<String> media) {
    }

    record MediaRef(String source, String publicUrl) {
    }

    private record DateValue(LocalDate date, LocalTime time) {
    }

    @PostMapping("/preview")
    public synchronized Report preview(@PathVariable UUID workspaceId, @RequestBody Request req) {
        access.admin(workspaceId);
        if (req == null || req.spreadsheetUrl() == null || req.spreadsheetUrl().length() > 2048)
            throw bad("Dán link tab Google Sheets đã kết nối.");
        String url = req.spreadsheetUrl().trim();
        var m = URL.matcher(url);
        var g = GID.matcher(url);
        if (!m.matches() || !g.find()) throw bad("Link Google Sheets phải có gid của tab.");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw bad("Link có gid không nhất quán.");
        var connections = db.query("""
                SELECT c.id,c.tab_name FROM google_sheet_connections c
                WHERE c.workspace_id=? AND c.spreadsheet_id=? AND c.tab_gid=? AND NOT c.threads_isolated
                  AND EXISTS(SELECT 1 FROM google_sheet_import_links l WHERE l.connection_id=c.id AND l.workspace_id=c.workspace_id AND l.enabled=TRUE)
                """, (rs, n) -> new Connection(rs.getObject(1, UUID.class), rs.getString(2)), workspaceId, m.group(1), gid);
        if (connections.size() != 1) throw bad("Tab chưa được admin kết nối và liên kết dữ liệu import.");
        var c = connections.getFirst();
        if (c.tab() == null || c.tab().isBlank() || c.tab().length() > 80 || c.tab().contains("'") || c.tab().contains("\n") || c.tab().contains("\r"))
            throw bad("Tên tab chưa hợp lệ.");
        List<SheetRow> rows = new ArrayList<>();
        for (int start = 1; start <= 10001; start += 200) {
            int end = Math.min(start + 199, 10002);
            var page = sheets.preview(workspaceId, new GoogleSheetsDto.PreviewRequest(url, "'" + c.tab() + "'!A" + start + ":I" + end));
            for (var row : page.rows()) {
                var cells = row.cells();
                if (row.rowNumber() == 1) {
                    if (!normalize(cell(cells, 1)).equals("noi dung") || !normalize(cell(cells, 5)).equals("ngay dang") || !normalize(cell(cells, 8)).equals("link facebook"))
                        throw bad("Cột B/F/I không đúng mẫu Nội dung/Ngày đăng/Link Facebook.");
                    continue;
                }
                if (cells.stream().allMatch(String::isBlank)) continue;
                if (row.rowNumber() > 10001) throw bad("Bảng vượt phạm vi kiểm tra 10.000 dòng.");
                rows.add(new SheetRow(row.rowNumber(), cell(cells, 1), cell(cells, 5), cell(cells, 8), mediaUrls(cell(cells, 3), cell(cells, 4))));
            }
            if (page.returnedRows() < end - start + 1) break;
        }
        var jobs = db.query("""
                WITH linked AS (
                    SELECT DISTINCT p.id,p.content,p.approval_status,p.status
                    FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                    JOIN excel_import_rows r ON r.import_id=e.id JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
                    WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled=TRUE
                )
                SELECT j.id AS job_id,p.content,j.status AS job_status,p.approval_status,p.status AS post_status,a.status AS account_status,
                       (j.facebook_connection_id IS NOT NULL AND EXISTS (
                           SELECT 1 FROM facebook_page_connections fc
                           WHERE fc.id = j.facebook_connection_id AND fc.social_account_id = a.id
                             AND fc.status = 'CONNECTED'
                             AND NULLIF(BTRIM(fc.access_token_encrypted), '') IS NOT NULL
                             AND (fc.token_expires_at IS NULL OR fc.token_expires_at > CURRENT_TIMESTAMP)
                             AND NOT EXISTS (
                                 SELECT 1 FROM facebook_authorized_identities fi
                                 WHERE fi.workspace_id = a.workspace_id
                                   AND fi.facebook_user_id = fc.facebook_user_id
                                   AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED')
                                        OR fi.token_expires_at <= CURRENT_TIMESTAMP)
                             )
                       )) AS token_valid,j.attempt_count,
                       (j.external_post_id IS NOT NULL OR j.published_url IS NOT NULL OR j.published_at IS NOT NULL) AS has_result,j.scheduled_at,
                       (j.processing_started_at IS NULL AND j.locked_until IS NULL AND j.next_retry_at IS NULL
                        AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs br WHERE br.publishing_job_id=j.id)
                        AND NOT EXISTS(SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)) AS schedule_editable
                FROM linked p JOIN publishing_jobs j ON j.post_id=p.id
                JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=? AND a.platform='FACEBOOK_PAGE'
                """, (rs, n) -> {
            var ts = rs.getTimestamp("scheduled_at");
            return new Job(rs.getObject("job_id", UUID.class), rs.getString("content"), rs.getString("job_status"), rs.getString("approval_status"), rs.getString("post_status"), rs.getString("account_status"), rs.getBoolean("token_valid"), rs.getInt("attempt_count"), rs.getBoolean("has_result"), ts == null ? null : ts.toInstant(), rs.getBoolean("schedule_editable"));
        }, c.id(), workspaceId, workspaceId);
        Map<String, List<Job>> index = new HashMap<>();
        for (var j : jobs) index.computeIfAbsent(j.content(), k -> new ArrayList<>()).add(j);
        Map<String, Integer> duplicates = new HashMap<>();
        for (var r : rows) duplicates.merge(r.content(), 1, Integer::sum);
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Detail> examples = new ArrayList<>();
        Instant now = Instant.now();
        Candidate candidate = null;
        List<DraftRow> draftRows = new ArrayList<>();
        for (var r : rows) {
            var matches = index.getOrDefault(r.content(), List.of());
            var j = matches.size() == 1 ? matches.getFirst() : null;
            String reason = classify(r.link(), r.content(), r.date(), duplicates.get(r.content()), matches, now);
            if ("DATE_MISMATCH".equals(reason) && j.scheduled().isAfter(now)
                    && exactSource(c.id(), workspaceId, r.row(), j.id())
                    && verifiedAllocation(c.id(), workspaceId, r.row(), j.id(), r.date(), j.scheduled(), now)) {
                reason = "FUTURE_MATCH";
            }
            if ("DATE_MISMATCH".equals(reason)) {
                var target = targetTime(r.date(), j.scheduled(), now);
                reason = target == null ? "DATE_MISMATCH_HOLD" : !j.scheduleEditable() ? "DATE_MISMATCH_LINKED" : "DATE_MISMATCH_FUTURE";
                if (target != null && j.scheduleEditable() && candidate == null) {
                    String oldTime = j.scheduled().atOffset(ZoneOffset.UTC).toString();
                    String newTime = target.toString();
                    candidate = new Candidate(r.row(), j.id(), r.content(), r.date(), oldTime, newTime, parse(r.date()).time() == null,
                            fingerprint(workspaceId, c.id(), r.row(), j.id(), r.content(), r.date(), oldTime, newTime));
                }
            }
            if ("FUTURE_MATCH".equals(reason) && j.scheduleEditable() && draftRows.size() < 10000
                    && j.scheduled().isAfter(now.plusSeconds(300)) && j.scheduled().isBefore(now.plus(Duration.ofDays(30)))
                    && exactSource(c.id(), workspaceId, r.row(), j.id()) && mediaMatches(j.id(), r.media())) {
                draftRows.add(new DraftRow(r.row(), j.id(), r.content(), j.scheduled().atOffset(ZoneOffset.UTC).toString(), r.media()));
            }
            counts.merge(reason, 1, Integer::sum);
            if (examples.size() < 30 && !Set.of("HAS_I", "FUTURE_MATCH").contains(reason))
                examples.add(new Detail(r.row(), reason, r.date(), j == null || j.scheduled() == null ? null : j.scheduled().atZone(VN).toLocalDateTime().toString()));
        }
        DraftPlan draft = draftRows.isEmpty() ? null : new DraftPlan(c.id(), List.copyOf(draftRows), draftToken(workspaceId, c.id(), draftRows));
        return new Report(rows.size(), counts, examples, candidate, draft);
    }

    // Check recorded provenance of the exact source row. This is not an approval or a new allocation.
    boolean verifiedAllocation(UUID connection, UUID workspace, int row, UUID job, String date, Instant assigned, Instant now) {
        var found = db.query("""
                SELECT r.reason,r.source_publish_date,e.publish_time,j.scheduled_at
                FROM google_sheet_import_links l
                JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                JOIN excel_import_rows r ON r.import_id=e.id
                JOIN publishing_jobs j ON j.post_id=r.post_id AND j.social_account_id=e.social_account_id
                JOIN posts p ON p.id=j.post_id AND p.workspace_id=e.workspace_id
                JOIN google_sheet_resolved_rows m ON m.connection_id=l.connection_id AND m.workspace_id=l.workspace_id AND m.import_id=r.import_id AND m.excel_row_id=r.id
                WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled
                  AND m.sheet_row_number=? AND j.id=? AND r.processing_status='AUTO_SCHEDULED'
                  AND j.status='PENDING' AND j.attempt_count=0
                  AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
                  AND r.reason LIKE 'EXPIRED_BATCH_V1|%'
                """, (rs, n) -> {
            var stamp = rs.getTimestamp("scheduled_at");
            return stamp != null && stamp.toInstant().equals(assigned) && ExpiredExcelAllocation.matches(
                    rs.getString("reason"), rs.getObject("source_publish_date", LocalDate.class),
                    rs.getObject("publish_time", LocalTime.class), date, assigned, now);
        }, connection, workspace, row, job);
        return found.size() == 1 && Boolean.TRUE.equals(found.getFirst());
    }

    // Only exact source row mappings, not content alone, are eligible for a draft.
    private boolean exactSource(UUID connection, UUID workspace, int row, UUID job) {
        Long n = db.queryForObject("""
                SELECT COUNT(*) FROM google_sheet_import_links l
                JOIN excel_import_rows r ON r.import_id=l.import_id
                JOIN excel_imports e ON e.id=r.import_id AND e.workspace_id=l.workspace_id
                JOIN publishing_jobs j ON j.post_id=r.post_id AND j.social_account_id=e.social_account_id
                JOIN google_sheet_resolved_rows m ON m.connection_id=l.connection_id AND m.workspace_id=l.workspace_id AND m.import_id=r.import_id AND m.excel_row_id=r.id
                WHERE l.connection_id=? AND l.workspace_id=? AND l.enabled
                  AND m.sheet_row_number=? AND j.id=?
                """, Long.class, connection, workspace, row, job);
        // Refuse ambiguous import rows even if a matching job is among them.
        Long all = db.queryForObject("""
                SELECT COUNT(*) FROM google_sheet_resolved_rows m
                WHERE m.connection_id=? AND m.workspace_id=? AND m.sheet_row_number=?
                """, Long.class, connection, workspace, row);
        return Long.valueOf(1).equals(n) && Long.valueOf(1).equals(all);
    }

    static List<String> mediaUrls(String first, String second) {
        List<String> out = new ArrayList<>();
        for (String cell : List.of(first, second))
            for (String line : cell.split("\\R")) if (!line.isBlank()) out.add(line.trim());
        return List.copyOf(out);
    }

    static boolean sameMedia(List<String> urls, List<MediaRef> refs) {
        if (urls.size() != refs.size()) return false;
        for (int i = 0; i < urls.size(); i++)
            if (!urls.get(i).equals(refs.get(i).source()) && !urls.get(i).equals(refs.get(i).publicUrl())) return false;
        return true;
    }

    private boolean mediaMatches(UUID job, List<String> urls) {
        var refs = db.query("""
                SELECT m.source_url,m.public_url FROM post_media m JOIN publishing_jobs j ON j.post_id=m.post_id
                WHERE j.id=? ORDER BY m.display_order,m.id
                """, (rs, n) -> new MediaRef(rs.getString(1), rs.getString(2)), job);
        return sameMedia(urls, refs);
    }

    static String draftToken(UUID workspace, UUID connection, List<DraftRow> rows) {
        List<Object> parts = new ArrayList<>(List.of("fanpage-draft-v1", workspace, connection, rows.size()));
        for (var r : rows) {
            parts.addAll(List.of(r.row(), r.jobId(), r.content(), r.scheduledAt(), r.media().size()));
            parts.addAll(r.media());
        }
        return fingerprint(parts.toArray());
    }

    @Transactional
    public FacebookBulkRunResponse createApprovedDraft(UUID workspaceId, DraftPlan plan) {
        validateApprovedDraft(workspaceId, plan);
        return bulkRuns.createSheet(access.userId(), new CreateFacebookBulkRunRequest(workspaceId, plan.rows().stream().map(DraftRow::jobId).toList()), plan.connectionId());
    }

    void appendApprovedJobs(UUID workspaceId, UUID run, DraftPlan plan) {
        validateApprovedDraft(workspaceId, plan);
        bulkRuns.appendPausedSheet(access.userId(), workspaceId, run, plan.connectionId(), plan.rows().stream().map(DraftRow::jobId).toList());
    }

    private void validateApprovedDraft(UUID workspaceId, DraftPlan plan) {
        access.admin(workspaceId);
        if (plan == null || plan.rows() == null || plan.rows().isEmpty() || plan.rows().size() > 10000)
            throw conflict("Không có đợt đủ điều kiện.");
        // Fixed order matches the existing bulk service. Hold jobs and their posts until DRAFT creation commits.
        for (var r : plan.rows().stream().sorted(Comparator.comparing(DraftRow::jobId)).toList()) {
            var locked = db.query("""
                    SELECT j.id FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
                    JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE j.id=? AND p.workspace_id=? AND a.workspace_id=p.workspace_id AND a.platform='FACEBOOK_PAGE'
                      AND p.content=? AND p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED')
                      AND j.scheduled_at=? AND j.scheduled_at>NOW()+INTERVAL '5 minutes'
                      AND j.status='PENDING' AND j.attempt_count=0 AND j.external_post_id IS NULL
                      AND j.published_url IS NULL AND j.published_at IS NULL AND j.locked_until IS NULL
                      AND j.processing_started_at IS NULL AND j.next_retry_at IS NULL
                    FOR UPDATE OF j,p
                    """, (rs, n) -> rs.getObject(1, UUID.class), r.jobId(), workspaceId, r.content(), OffsetDateTime.parse(r.scheduledAt()));
            if (locked.size() != 1 || !exactSource(plan.connectionId(), workspaceId, r.row(), r.jobId()) || !mediaMatches(r.jobId(), r.media()))
                throw conflict("Job hoặc media đã thay đổi; không tạo nháp.");
        }
        // The bulk service rechecks job eligibility and membership before linking.
    }

    @PostMapping("/reconcile-one")
    @Transactional
    public synchronized ApplyResult reconcileOne(@PathVariable UUID workspaceId, @RequestBody ApplyRequest req) {
        access.admin(workspaceId);
        if (req == null || req.previewToken() == null || !req.previewToken().matches("[0-9a-f]{64}"))
            throw bad("Cần kiểm tra dữ liệu và xác nhận lại.");
        var report = preview(workspaceId, new Request(req.spreadsheetUrl()));
        var c = report.candidate();
        if (c == null || !c.previewToken().equals(req.previewToken()))
            throw conflict("Dữ liệu hoặc lịch đã thay đổi. Kiểm tra lại trước khi xác nhận.");
        // Hold the original job and post row until the existing service has rechecked eligibility.
        var locked = db.query("""
                SELECT j.id FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
                JOIN social_accounts a ON a.id=j.social_account_id
                WHERE j.id=? AND p.workspace_id=? AND a.workspace_id=p.workspace_id AND a.platform='FACEBOOK_PAGE'
                  AND p.content=? AND j.scheduled_at=? AND j.status='PENDING' AND j.attempt_count=0
                  AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
                  AND j.locked_until IS NULL AND j.processing_started_at IS NULL AND j.next_retry_at IS NULL
                FOR UPDATE OF j,p
                """, (rs, n) -> rs.getObject(1, UUID.class), c.jobId(), workspaceId, c.content(), OffsetDateTime.parse(c.oldTime()));
        if (locked.size() != 1) throw conflict("Job đã thay đổi hoặc đang xử lý; không đổi lịch.");
        var target = OffsetDateTime.parse(c.newTime());
        if (!target.isAfter(OffsetDateTime.now().plusMinutes(5))) throw conflict("Lịch đã quá gần; không đổi lịch.");
        // Existing service checks workspace admin, pending status, approvals, account, bulk/campaign membership and time collisions.
        publishingJobs.reschedulePending(c.jobId(), target);
        return new ApplyResult(c.row(), target.toString(), "Đã cập nhật một lịch tương lai theo cột F. Không gửi bài.");
    }

    static OffsetDateTime targetTime(String date, Instant existing, Instant now) {
        DateValue d = parse(date);
        if (d == null || existing == null) return null;
        // A date-only cell retains the existing job's local clock time; never invent a new hour.
        LocalTime time = d.time() == null ? existing.atZone(VN).toLocalTime() : d.time();
        var target = LocalDateTime.of(d.date(), time).atZone(VN).toOffsetDateTime();
        if (!target.toInstant().isAfter(now.plusSeconds(300)) || target.toInstant().isAfter(now.plus(Duration.ofDays(30))))
            return null;
        return target;
    }

    static String fingerprint(Object... values) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            for (Object v : values) {
                byte[] b = Objects.toString(v, "").getBytes(StandardCharsets.UTF_8);
                md.update(java.nio.ByteBuffer.allocate(4).putInt(b.length).array());
                md.update(b);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    static String classify(String link, String content, String date, int sheetMatches, List<Job> jobs, Instant now) {
        if (!link.isBlank()) return "HAS_I";
        if (content.isBlank()) return "NO_CONTENT";
        if (sheetMatches != 1 || jobs.size() > 1) return "AMBIGUOUS";
        if (jobs.isEmpty()) return "NO_JOB";
        Job j = jobs.getFirst();
        if ("PUBLISHED".equals(j.status())) return "PUBLISHED_NO_I";
        if (j.hasResult() || j.attempts() != 0 || !"PENDING".equals(j.status())) return "JOB_REVIEW";
        if (!"APPROVED".equals(j.approval()) || !Set.of("READY", "SCHEDULED").contains(Objects.toString(j.postStatus(), "")))
            return "APPROVAL_REVIEW";
        if (!"CONNECTED".equals(j.accountStatus()) || !j.tokenValid()) return "ACCOUNT_REVIEW";
        DateValue d = parse(date);
        if (d == null || j.scheduled() == null) return "DATE_REVIEW";
        var scheduled = j.scheduled().atZone(VN);
        if (!d.date().equals(scheduled.toLocalDate()) || (d.time() != null && !d.time().equals(scheduled.toLocalTime().withSecond(0).withNano(0))))
            return "DATE_MISMATCH";
        return j.scheduled().isAfter(now) ? "FUTURE_MATCH" : "DUE_OR_OVERDUE";
    }

    private static DateValue parse(String value) {
        for (String pattern : List.of("d/M/uuuu H:mm", "d-M-uuuu H:mm", "uuuu-MM-dd H:mm", "d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd")) {
            try {
                var f = DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT);
                if (pattern.contains("H")) {
                    var dt = LocalDateTime.parse(value, f);
                    return new DateValue(dt.toLocalDate(), dt.toLocalTime());
                }
                return new DateValue(LocalDate.parse(value, f), null);
            } catch (DateTimeException ignored) {
            }
        }
        return null;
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
