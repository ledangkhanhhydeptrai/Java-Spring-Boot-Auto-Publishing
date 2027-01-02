package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.excelimport.dto.ExcelImportDto;
import com.socialhub.excelimport.service.interfaces.ExcelImportService;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.grouppublishingtask.dispatch.UnipileAccountService;
import com.socialhub.media.drive.DriveMediaCenterService;
import com.socialhub.security.AccessService;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.file.Files;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.Semaphore;

/**
 * Explicit, paged Threads, Fanpage or Group draft import. No scheduling, approval, publishing, or Sheet writes.
 */
@Service
public class CompanySheetDraftService {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetSourceService sources;
    private final ExcelImportService importer;
    private final DriveMediaCenterService drive;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final boolean fanpageEnabled;
    private final boolean groupEnabled;
    private final UnipileAccountService groupAccounts;
    private final Semaphore slots = new Semaphore(2);

    public CompanySheetDraftService(JdbcTemplate db, AccessService access, CompanySheetSourceService sources,
                                    ExcelImportService importer, DriveMediaCenterService drive, PlatformTransactionManager manager,
                                    UnipileAccountService groupAccounts,
                                    @Value("${app.company-sheet.draft-import.enabled:false}") boolean enabled,
                                    @Value("${app.company-sheet.fanpage-draft.enabled:false}") boolean fanpageEnabled,
                                    @Value("${app.company-sheet.group-draft.enabled:false}") boolean groupEnabled) {
        this.db = db;
        this.access = access;
        this.sources = sources;
        this.importer = importer;
        this.drive = drive;
        this.tx = new TransactionTemplate(manager);
        this.enabled = enabled;
        this.fanpageEnabled = fanpageEnabled;
        this.groupEnabled = groupEnabled;
        this.groupAccounts = groupAccounts;
    }

    public record Account(UUID id, String name) {
    }

    public record GroupAccount(String id, String name) {
    }

    public record DuplicateDetail(String kind, String brand, Integer rowNumber, String platform) {
    }

    public record Finding(int rowNumber, CompanySheetDraftRules.Decision decision, CompanySheetRows.Reason reason,
                          String mediaType, DuplicateDetail duplicateDetail) {
    }

    public record Preview(UUID sourceId, int startRow, int endRow, Integer nextRow, boolean scanLimitReached,
                          List<Account> sharedAccounts, UUID importAnchor, int eligible, List<Finding> findings,
                          String fingerprint, boolean confirmEnabled, boolean dispatchIntegrated, String targetPlatform,
                          List<GroupAccount> sharedGroupAccounts) {
    }

    public record Request(Integer startRow, String fingerprint, boolean confirmImport) {
    }

    public record Result(UUID sourceId, UUID importId, int imported, Integer nextRow, boolean dispatchIntegrated,
                         int deferredMediaRows, Integer mediaResumeRow, boolean mediaUploadRetry, int localVideoDeferredRows, Integer durationBlockedRow, String imageWaitState) {
        public Result(UUID sourceId, UUID importId, int imported, Integer nextRow, boolean dispatchIntegrated,
                      int deferredMediaRows) {
            this(sourceId, importId, imported, nextRow, dispatchIntegrated, deferredMediaRows, null, false, 0, null, null);
        }
    }

    private record Plan(Preview preview, List<CompanySheetRows.Row> selected, Set<Integer> heldRows) {
    }

    private record StoredMedia(String type, String source, String publicUrl) {
    }

    boolean importEnabled(String platform) {
        return enabled && ("THREADS".equals(platform) || ("FACEBOOK_PAGE".equals(platform) && fanpageEnabled) || ("FACEBOOK_GROUP".equals(platform) && groupEnabled));
    }

    private List<Account> accounts(UUID workspace, String platform) {
        if ("FACEBOOK_PAGE".equals(platform)) return List.copyOf(db.query("""
                SELECT a.id,a.display_name FROM social_accounts a
                WHERE a.workspace_id=? AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
                  AND EXISTS (SELECT 1 FROM facebook_page_connections c WHERE c.social_account_id=a.id
                    AND c.status='CONNECTED' AND nullif(btrim(c.access_token_encrypted),'') IS NOT NULL
                    AND (c.token_expires_at IS NULL OR c.token_expires_at>now()))
                ORDER BY a.id
                """, (rs, n) -> new Account(rs.getObject(1, UUID.class), rs.getString(2)), workspace));
        if (!"THREADS".equals(platform)) throw conflict("Nền tảng chưa được hỗ trợ");
        return List.copyOf(db.query("""
                SELECT id,display_name FROM social_accounts
                WHERE workspace_id=? AND platform='THREADS' AND status='CONNECTED' AND token_expires_at>now()
                ORDER BY id
                """, (rs, n) -> new Account(rs.getObject(1, UUID.class), rs.getString(2)), workspace));
    }

    public Preview preview(UUID w, UUID source, Request request) {
        return previewInternal(w,source,request,false);
    }
    Preview previewOrderedHead(UUID w,UUID source,Request request) {
        return previewInternal(w,source,request,true);
    }
    private Preview previewInternal(UUID w, UUID source, Request request, boolean orderedHead) {
        access.admin(w);
        if (request == null || request.confirmImport()) throw bad("Preview không được xác nhận import");
        if (!slots.tryAcquire()) throw busy();
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) throw busy();
            return plan(w, source, sources.auditSource(w, source, request.startRow(),orderedHead)).preview();
        } finally {
            slots.release();
        }
    }

    /**
     * Read-only estimate based on locally imported Threads drafts.
     */
    record GoalCount(
            int eligible,
            int inspected,
            int excluded,
            int completed,
            int pages
    ) {
    }

    GoalCount goalCount(UUID w, UUID source) {
        access.admin(w);

        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM company_sheet_sources
                    WHERE id = ?
                      AND workspace_id = ?
                      AND target_platform = 'THREADS'
                )
                """, Boolean.class, source, w))) {
            throw bad("Không tìm thấy nguồn Threads trong workspace");
        }

        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) {
                throw busy();
            }

            return Objects.requireNonNull(db.queryForObject("""
                            WITH candidates AS (
                                SELECT
                                    d.source_row_number,
                            
                                    (
                                        p.status = 'PUBLISHED'
                                        OR EXISTS (
                                            SELECT 1
                                            FROM publishing_jobs j
                                            WHERE j.post_id = p.id
                                              AND j.status = 'PUBLISHED'
                                        )
                                        OR EXISTS (
                                            SELECT 1
                                            FROM company_sheet_receipt_writeback x
                                            WHERE x.source_id = d.source_id
                                              AND x.source_row_number = d.source_row_number
                                        )
                                    ) AS completed,
                            
                                    (
                                        d.hold_reason IS NULL
                                        AND p.content IS NOT NULL
                                        AND char_length(btrim(p.content)) > 0
                                        AND char_length(p.content) <= 500
                            
                                        AND NOT EXISTS (
                                            SELECT 1
                                            FROM company_sheet_receipt_writeback x
                                            WHERE x.source_id = d.source_id
                                              AND x.source_row_number = d.source_row_number
                                        )
                            
                                        AND NOT EXISTS (
                                            SELECT 1
                                            FROM group_publishing_tasks t
                                            WHERE t.post_id = p.id
                                        )
                            
                                        AND (
                                            (
                                                p.status = 'DRAFT'
                                                AND p.approval_status = 'NOT_SUBMITTED'
                                                AND NOT EXISTS (
                                                    SELECT 1
                                                    FROM publishing_jobs j
                                                    WHERE j.post_id = p.id
                                                )
                                            )
                                            OR
                                            (
                                                p.status IN ('READY', 'SCHEDULED')
                                                AND p.approval_status = 'APPROVED'
                            
                                                AND (
                                                    SELECT count(*)
                                                    FROM publishing_jobs j
                                                    WHERE j.post_id = p.id
                                                ) = 1
                            
                                                AND EXISTS (
                                                    SELECT 1
                                                    FROM publishing_jobs j
                                                    JOIN company_sheet_dispatch_jobs m
                                                      ON m.job_id = j.id
                                                    WHERE j.post_id = p.id
                                                      AND m.source_id = d.source_id
                                                      AND m.source_row_number = d.source_row_number
                                                      AND j.status = 'PENDING'
                                                      AND j.attempt_count = 0
                                                      AND j.external_post_id IS NULL
                                                      AND j.published_at IS NULL
                                                      AND j.published_url IS NULL
                                                )
                                            )
                                        )
                                    ) AS eligible
                            
                                FROM company_sheet_draft_rows d
                            
                                JOIN company_sheet_sources s
                                  ON s.id = d.source_id
                            
                                JOIN posts p
                                  ON p.id = d.post_id
                                 AND p.workspace_id = s.workspace_id
                            
                                WHERE s.id = ?
                                  AND s.workspace_id = ?
                                  AND s.target_platform = 'THREADS'
                            )
                            SELECT
                                count(*) FILTER (
                                    WHERE eligible AND NOT completed
                                )::int AS eligible,
                            
                                count(*)::int AS inspected,
                            
                                count(*) FILTER (
                                    WHERE NOT eligible AND NOT completed
                                )::int AS excluded,
                            
                                count(*) FILTER (
                                    WHERE completed
                                )::int AS completed
                            
                            FROM candidates
                            """,
                    (rs, rowNum) -> new GoalCount(
                            rs.getInt("eligible"),
                            rs.getInt("inspected"),
                            rs.getInt("excluded"),
                            rs.getInt("completed"),
                            0
                    ),
                    source,
                    w
            ));
        }
    }

    private record ExistingMedia(UUID post, boolean managed, boolean present, String url,
                                 UUID source, String brand, Integer row, String platform) {
    }

    /**
     * Same-source and unknown-history conflicts always take precedence over other-source matches.
     */
    private DuplicateDetail workspaceDuplicate(UUID w, UUID source, CompanySheetRows.Row row, boolean mediaAware) {
        return workspaceDuplicate(w,source,row,mediaAware,null);
    }

    private DuplicateDetail workspaceDuplicate(UUID w, UUID source, CompanySheetRows.Row row, boolean mediaAware, UUID excludedPost) {
        if (!mediaAware) return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM posts WHERE workspace_id=? AND content=?)", Boolean.class, w, row.content()))
                ? new DuplicateDetail("WORKSPACE_CONTENT", null, null, null) : null;
        var existing = db.query("""
                SELECT p.id,d.post_id IS NOT NULL,pm.id IS NOT NULL,pm.source_url,
                       s.id,s.brand_name,CASE WHEN s.id IS NOT NULL THEN d.source_row_number END,s.target_platform
                FROM posts p LEFT JOIN post_media pm ON pm.post_id=p.id
                LEFT JOIN company_sheet_draft_rows d ON d.post_id=p.id
                LEFT JOIN company_sheet_sources s ON s.id=d.source_id AND s.workspace_id=p.workspace_id
                WHERE p.workspace_id=? AND p.content=? AND p.id IS DISTINCT FROM CAST(? AS uuid)
                  AND NOT EXISTS (SELECT 1 FROM company_sheet_sources current_cycle
                    WHERE current_cycle.id=? AND current_cycle.workspace_id=p.workspace_id
                      AND current_cycle.archived_at IS NULL AND current_cycle.republish_cycle>1
                      AND s.archived_at IS NOT NULL
                      AND coalesce(s.republish_root_id,s.id)=coalesce(current_cycle.republish_root_id,current_cycle.id)
                      AND s.republish_cycle<current_cycle.republish_cycle)
                ORDER BY p.id,pm.display_order,pm.id
                """, (rs, n) -> new ExistingMedia(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3), rs.getString(4),
                rs.getObject(5, UUID.class), rs.getString(6), rs.getObject(7, Integer.class), rs.getString(8)), w, row.content(), excludedPost, source);
        Map<UUID, List<ExistingMedia>> byPost = new LinkedHashMap<>();
        for (var media : existing) byPost.computeIfAbsent(media.post(), key -> new ArrayList<>()).add(media);
        DuplicateDetail exact = null;
        for (var items : byPost.values()) {
            var first = items.getFirst();
            var urls = items.stream().filter(ExistingMedia::present).map(ExistingMedia::url).toList();
            var evidence = CompanySheetDraftRules.mediaEvidence(row, first.managed() && first.source() != null, urls);
            if (evidence == CompanySheetDraftRules.MediaEvidence.UNKNOWN_HISTORY)
                return new DuplicateDetail("UNKNOWN_HISTORY", first.brand(), first.row(), first.platform());
            if (evidence == CompanySheetDraftRules.MediaEvidence.SAME_MEDIA) {
                boolean same = source.equals(first.source());
                if (CompanySheetDraftRules.allowSameSourceMediaReuse(row, same, first.row())) continue;
                if (same || exact == null || (!"SAME_SOURCE_MEDIA".equals(exact.kind()) && !"THREADS".equals(first.platform())))
                    exact = new DuplicateDetail(same ? "SAME_SOURCE_MEDIA" : "OTHER_SOURCE_MEDIA",
                            first.brand(), first.row(), first.platform());
            }
        }
        return exact;
    }

    private Plan plan(UUID w, UUID source, CompanySheetAuditService.Page page) {
        return plan(w, source, page, new HashSet<>());
    }

    private Plan plan(UUID w, UUID source, CompanySheetAuditService.Page page, Set<String> seen) {
        var registered = sources.get(w, source);
        String platform = registered.targetPlatform();
        boolean group = "FACEBOOK_GROUP".equals(platform);
        // Only explicitly enabled shared-pool Threads sources gain independent held imports.
        boolean poolMode = "THREADS".equals(platform) && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM company_sheet_multibrand_modes WHERE workspace_id=? AND account_source='WORKSPACE_POOL')
                """, Boolean.class, w));
        if (group && registered.facebookGroupId() == null) throw conflict("Sheet chưa có Group đích");
        var pool = group ? List.<Account>of() : accounts(w, platform);
        // Provider-scoped cached accounts are sufficient for DRAFT only. Live membership
        // must be verified again before task creation or dispatch, never here by assumption.
        var groupPool = group ? groupAccounts.list(w).stream().filter(a -> "running".equals(a.status()) && !a.locked() && !a.paused())
                .map(a -> new GroupAccount(a.id(), a.name())).sorted(Comparator.comparing(GroupAccount::id)).toList() : List.<GroupAccount>of();
        UUID anchor = pool.isEmpty() ? null : pool.getFirst().id();
        Map<Integer, CompanySheetDraftRules.Binding> prior = new HashMap<>();
        Set<String> priorFingerprints = new HashSet<>();
        Set<Integer> previouslyHeld = new HashSet<>();
        db.query("""
                SELECT d.source_row_number,d.fingerprint,d.post_id IS NOT NULL AS post_exists,d.hold_reason
                FROM company_sheet_draft_rows d JOIN company_sheet_sources s ON s.id=d.source_id
                WHERE s.workspace_id=? AND s.id=?
                """, rs -> {
            var b = new CompanySheetDraftRules.Binding(rs.getInt(1), rs.getString(2), rs.getBoolean(3));
            prior.put(b.row(), b);
            priorFingerprints.add(b.fingerprint());
            if (rs.getString(4) != null) previouslyHeld.add(b.row());
        }, w, source);
        List<CompanySheetRows.Row> selected = new ArrayList<>();
        Set<Integer> heldRows = new HashSet<>();
        List<Finding> findings = new ArrayList<>();
        List<String> fields = new ArrayList<>(List.of("company-draft-v3", Boolean.toString(poolMode), platform, w.toString(), access.userId().toString(), source.toString(),
                page.spreadsheetId(), page.gid(), page.tabName(), Integer.toString(page.startRow()), Integer.toString(page.endRow())));
        pool.forEach(a -> fields.add(a.id().toString()));
        if (group) {
            fields.add(registered.facebookGroupId().toString());
            groupPool.forEach(a -> fields.add(a.id()));
        }
        for (var row : page.rows()) {
            boolean mediaAware = "THREADS".equals(platform);
            DuplicateDetail duplicate = row.reason() == CompanySheetRows.Reason.ELIGIBLE && !prior.containsKey(row.rowNumber())
                    ? workspaceDuplicate(w, source, row, mediaAware) : null;
            boolean hold = duplicate != null && CompanySheetDraftRules.importAsHeld(poolMode, duplicate.kind(), duplicate.platform());
            boolean existing = duplicate != null && !hold;
            var decision = group && row.reason() == CompanySheetRows.Reason.ELIGIBLE && !CompanySheetDraftRules.supportedGroupMedia(row)
                    ? CompanySheetDraftRules.Decision.UNSUPPORTED_GROUP_MEDIA
                    : CompanySheetDraftRules.decide(row, prior, priorFingerprints, seen, existing, group ? !groupPool.isEmpty() : anchor != null, mediaAware);
            decision = CompanySheetDraftRules.withHold(decision, hold, previouslyHeld.contains(row.rowNumber()));
            if (decision == CompanySheetDraftRules.Decision.READY_HELD) heldRows.add(row.rowNumber());
            DuplicateDetail detail = switch (decision) {
                case READY_HELD ->
                        new DuplicateDetail("CROSS_SOURCE_HOLD", duplicate.brand(), duplicate.rowNumber(), duplicate.platform());
                case IMPORTED_HELD -> new DuplicateDetail("IMPORTED_HOLD", null, null, platform);
                case DUPLICATE_CONTENT ->
                        (duplicate == null || hold ? new DuplicateDetail("PAGE_DUPLICATE", null, null, null) : duplicate);
                default -> null;
            };
            findings.add(new Finding(row.rowNumber(), decision, row.reason(), row.mediaType(), detail));
            fields.add(Integer.toString(row.rowNumber()));
            fields.add(decision.name());
            fields.add(row.reason().name());
            fields.add(Objects.toString(row.fingerprint(), ""));
            fields.add(row.subject()); // preview binds B without changing existing dedup fingerprints
            if (CompanySheetDraftRules.selected(decision)) selected.add(row);
        }
        return new Plan(new Preview(source, page.startRow(), page.endRow(), page.nextRow(), page.scanLimitReached(), pool, anchor,
                selected.size(), List.copyOf(findings), CompanySheetDraftRules.fingerprint(fields), importEnabled(platform), false, platform, groupPool), List.copyOf(selected), Set.copyOf(heldRows));
    }

    public Result confirm(UUID w, UUID source, Request request) {
        return confirmInternal(w, source, request, null,false);
    }

    // Only the internal discovery service can supply a claim, never the public API.
    Result confirmAutomatic(UUID w, UUID source, Request request, UUID claim) {
        return confirmInternal(w, source, request, Objects.requireNonNull(claim),false);
    }

    Result confirmOrderedHead(UUID w, UUID source, Request request, UUID claim) {
        return confirmInternal(w,source,request,Objects.requireNonNull(claim),true);
    }
    private Result confirmInternal(UUID w, UUID source, Request request, UUID claim, boolean orderedHead) {
        access.admin(w);
        if (!enabled) throw conflict("Company Sheet draft import chưa bật");
        if (request == null || !request.confirmImport() || request.fingerprint() == null || !request.fingerprint().matches("[a-f0-9]{64}"))
            throw bad("Cần fingerprint từ preview và confirmImport=true");
        if (!slots.tryAcquire()) throw busy();
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) throw busy();
            // Read actual company tab again; never accept cells or account IDs from the client.
            // Prepare persistent media receipts outside the draft transaction. A failed
            // import must not roll back the receipt for an already uploaded file.
            // Only an explicitly authorized background claim may auto-upload.
            final CompanySheetMediaBatch preparation;
            if (claim != null) {
                requireAutomaticClaim(w, source, claim);
                var initial = plan(w, source, sources.auditSource(w, source, request.startRow(),orderedHead));
                if (!initial.preview().confirmEnabled() || !initial.preview().fingerprint().equals(request.fingerprint()))
                    throw conflict("Sheet, tài khoản hoặc dữ liệu import thay đổi; preview lại");
                if (initial.selected().isEmpty()) throw conflict("Không có dòng mới đủ điều kiện");
                preparation = prepareMediaBatch(w, source, claim, initial.selected(),
                        "THREADS".equals(initial.preview().targetPlatform()), initial.preview().targetPlatform());
            } else {
                preparation = null; // manual confirmation retains its original validation path
            }
            // Re-read after uploads; the transaction below still verifies the exact
            // fingerprint, actor, lease, approval and source binding before creating posts.
            var page = sources.auditSource(w, source, request.startRow(),orderedHead);
            return Objects.requireNonNull(tx.execute(status -> {
                access.admin(w);
                if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?,0))", Boolean.class, "sheet-draft:" + w)))
                    throw busy();
                // Serialize against registry changes and ensure workspace ownership.
                var locked = db.query("SELECT id FROM company_sheet_sources WHERE workspace_id=? AND id=? AND archived_at IS NULL FOR UPDATE", (rs, n) -> rs.getObject(1, UUID.class), w, source);
                if (locked.size() != 1) throw conflict("Nguồn Sheet không còn tồn tại");
                if (claim != null) {
                    var authorized = db.query("""
                            SELECT d.source_id FROM company_sheet_discovery d
                            JOIN company_sheet_sources s ON s.id=d.source_id
                            WHERE s.workspace_id=? AND s.id=? AND s.desired_enabled=true
                              AND d.auto_enabled=true AND d.actor_user_id=?
                              AND d.lease_token=? AND d.lease_until>now()
                            FOR UPDATE OF d
                            """, (rs, n) -> rs.getObject(1, UUID.class), w, source, access.userId(), claim);
                    if (authorized.size() != 1) throw conflict("Sheet đã dừng hoặc quyền chạy tự động đã thay đổi");
                }
                var plan = plan(w, source, page);
                var p = plan.preview();
                if (!p.confirmEnabled()) throw conflict("Company Sheet draft import chưa bật cho nền tảng này");
                if (!p.fingerprint().equals(request.fingerprint()))
                    throw conflict("Sheet, tài khoản hoặc dữ liệu import thay đổi; preview lại");
                if (plan.selected().isEmpty()) throw conflict("Không có dòng mới đủ điều kiện");
                // Only fully verified rows are selected, AFTER revalidating the complete
                // preview fingerprint and lease. Unbound rows remain eligible for a future scan.
                var selected = preparation == null ? plan.selected() :
                        plan.selected().stream().filter(row -> preparation.readyRows().contains(row.rowNumber())).toList();
                int invalid = preparation == null ? 0 : preparation.invalidRows();
                Integer resume = preparation == null ? null : preparation.resumeRow();
                boolean uploadRetry = preparation != null && preparation.uploadRetry();
                int localDeferred = preparation == null ? 0 : preparation.localVideoDeferredRows();
                Integer durationBlocked = preparation == null ? null : preparation.durationBlockedRow();
                String imageWait = preparation == null ? null : preparation.imageWaitState();
                if (selected.isEmpty())
                    return new Result(source, null, 0, p.nextRow(), false, invalid, resume, uploadRetry, localDeferred, durationBlocked, imageWait);
                for (var row : selected) {
                    String media = CompanySheetDraftRules.mediaCell(row);
                    if (DriveMediaCenterService.containsDrive(media, "")) {
                        if (drive.beginThreadsImport(w) == null) throw conflict("Cần bật Persistent Drive Mapping");
                        try {
                            drive.requireApprovedSources(w, media, "");
                        } catch (IllegalArgumentException ex) {
                            throw conflict("Media Drive chưa được cấp quyền hoặc không hợp lệ; kiểm tra dòng " + row.rowNumber());
                        }
                    }
                }
                // Anchor is required by legacy import metadata only. It is NOT the eventual publishing account.
                ExcelImportDto.View imported = "FACEBOOK_GROUP".equals(p.targetPlatform())
                        ? importer.importCompanyGroupSheet(w, workbook(source, selected), LocalTime.of(9, 0), selected.size())
                        : "FACEBOOK_PAGE".equals(p.targetPlatform())
                        ? importer.importCompanyFanpageSheet(w, workbook(source, selected), p.importAnchor(), LocalTime.of(9, 0), selected.size())
                        : importer.importCompanyThreadsSheet(w, workbook(source, selected), p.importAnchor(), LocalTime.of(9, 0), selected.size());
                if (!Objects.equals(imported.importedRows(), selected.size()) || !Objects.equals(imported.skippedRows(), 0))
                    throw conflict("Số bài DRAFT không khớp; rollback toàn bộ trang");
                for (var row : selected) {
                    var posts = db.query("""
                            SELECT p.id FROM excel_import_rows r JOIN posts p ON p.id=r.post_id
                            WHERE r.import_id=? AND r.source_row_number=? AND p.workspace_id=? AND p.status='DRAFT'
                              AND p.approval_status='NOT_SUBMITTED' AND p.scheduled_at IS NULL AND p.content=?
                            """, (rs, n) -> rs.getObject(1, UUID.class), imported.id(), row.rowNumber(), w, row.content());
                    if (posts.size() != 1) throw conflict("Không xác minh được DRAFT đúng dòng; rollback");
                    UUID post = posts.getFirst();
                    verifyMedia(w, post, row);
                    if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM publishing_jobs WHERE post_id=?) OR EXISTS(SELECT 1 FROM group_publishing_tasks WHERE post_id=?)", Boolean.class, post, post)))
                        throw conflict("Import bất ngờ tạo job; rollback");
                    if (db.update("INSERT INTO company_sheet_draft_rows(source_id,source_row_number,fingerprint,post_id,hold_reason,subject) VALUES(?,?,?,?,?,?)",
                            source, row.rowNumber(), CompanySheetDraftRules.bindingFingerprint(row, "THREADS".equals(p.targetPlatform())),
                            post, plan.heldRows().contains(row.rowNumber()) ? "CROSS_SOURCE_DUPLICATE" : null, row.subject()) != 1)
                        throw conflict("Không lưu được liên kết nguồn; rollback");
                }
                return new Result(source, imported.id(), selected.size(), p.nextRow(), false, invalid, resume, uploadRetry, localDeferred, durationBlocked, imageWait);
            }));
        } finally {
            slots.release();
        }
    }

    // Internal signal, not an API response: mappings are durable, keep the same
    // page cursor and finish preparation on a later scan without counting an error.
    static final class MediaPreparationPending extends RuntimeException {
    }

    private void requireAutomaticClaim(UUID w, UUID source, UUID claim) {
        access.admin(w);
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM company_sheet_discovery d
                JOIN company_sheet_sources s ON s.id=d.source_id
                WHERE s.workspace_id=? AND s.id=? AND s.desired_enabled=true
                  AND d.auto_enabled=true AND d.actor_user_id=? AND d.lease_token=?
                  AND d.lease_until>now())
                """, Boolean.class, w, source, access.userId(), claim)))
            throw conflict("Sheet đã dừng hoặc quyền chạy tự động đã thay đổi");
    }

    // Package-private for regression tests. Only called by the authorized automatic path.
    Set<Integer> prepareAutomaticMedia(UUID w, UUID source, UUID claim, List<CompanySheetRows.Row> rows) {
        var batch = prepareMediaBatch(w, source, claim, rows, false);
        Set<Integer> blocked = new LinkedHashSet<>();
        for (var row : rows) if (!batch.readyRows().contains(row.rowNumber())) blocked.add(row.rowNumber());
        return Set.copyOf(blocked);
    }

    CompanySheetMediaBatch prepareMediaBatch(UUID w, UUID source, UUID claim, List<CompanySheetRows.Row> rows, boolean incremental) {
        return prepareMediaBatch(w, source, claim, rows, incremental, "THREADS");
    }

    CompanySheetMediaBatch prepareMediaBatch(UUID w, UUID source, UUID claim, List<CompanySheetRows.Row> rows, boolean incremental, String platform) {
        return prepareMediaBatch(w,source,rows,incremental,platform,()->requireAutomaticClaim(w,source,claim),()->{
            // The longer cached encode can take 10 minutes. Do not enter
            // a video conversion late in a 20-minute automatic claim.
            if(incremental && "THREADS".equals(platform) && !Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM company_sheet_discovery
                    WHERE source_id=? AND lease_token=? AND lease_until>now()+interval '12 minutes')
                    """,Boolean.class,source,claim))) throw new MediaPreparationPending();
        });
    }

    private CompanySheetMediaBatch prepareMediaBatch(UUID w, UUID source, List<CompanySheetRows.Row> rows,
                                                     boolean incremental, String platform, Runnable authorize, Runnable beforeVideoConversion) {
        int uploaded = 0;
        long started = System.nanoTime();
        Set<String> checked = new HashSet<>();
        var batch = new CompanySheetMediaBatch.Builder(rows.stream().map(CompanySheetRows.Row::rowNumber).toList());
        for (var row : rows) {
            boolean valid = true;
            // Yield after a bounded elapsed slice, even when all assets use cached mappings.
            if (incremental && batch.hasVisited() && System.nanoTime() - started >= java.util.concurrent.TimeUnit.MINUTES.toNanos(2))
                return batch.yieldBefore(row.rowNumber());
            for (var media : row.media()) {
                String url = media.sourceUrl();
                if (!DriveMediaCenterService.containsDrive(url, "")) continue;
                String key = media.expectedType() + "\n" + url;
                if (checked.contains(key)) continue;
                authorize.run();
                if (drive.beginThreadsImport(w) == null) throw conflict("Cần bật Persistent Drive Mapping");
                String stage = "RESTORE";
                try {
                    var restored = drive.restoreCompanyMedia(w, new DriveMediaCenterService.Request(url, "", null, false), platform);
                    // O:Y is one file per cell. Never discard or substitute an attachment.
                    requireSingleMedia(restored, media.expectedType());
                    if (restored.items().getFirst().publicUrl() == null) {
                        if (mediaBudgetReached(uploaded, System.nanoTime() - started)) {
                            if (incremental) return batch.yieldBefore(row.rowNumber());
                            throw new MediaPreparationPending();
                        }
                        authorize.run();
                        if ("VIDEO".equals(media.expectedType())) beforeVideoConversion.run();
                        stage = "CONVERT";
                        // Count attempts, not only successes, against the existing upload budget.
                        uploaded++;
                        var result = drive.convertCompanyMedia(w, new DriveMediaCenterService.Request(url, "", restored.fingerprint(), true), platform);
                        requireSingleMedia(result, media.expectedType());
                        if (result.items().getFirst().publicUrl() == null)
                            throw conflict("Chưa có mapping Cloudinary sau chuyển đổi");
                        org.slf4j.LoggerFactory.getLogger(getClass()).info(
                                "Company Sheet media prepared source={} row={} column={}", source, row.rowNumber(), media.column());
                    }
                    // Cache only verified media. A bad shared URL must not let another row pass.
                    checked.add(key);
                } catch (ApiException ex) {
                    String reason = ex instanceof RowMediaMismatch mismatch ? mismatch.reason
                            : ex instanceof DriveMediaCenterService.UnsupportedMediaMime ? "MEDIA_UNSUPPORTED_MIME"
                            : ex instanceof DriveMediaCenterService.MediaSizeRejected ? "MEDIA_SIZE_EXCEEDED"
                            : ex instanceof DriveMediaCenterService.VideoRejected rejected ? rejected.reason
                            : incremental && "THREADS".equals(platform) && ex instanceof DriveMediaCenterService.MissingMediaRevision
                            ? "MEDIA_REVISION_METADATA_MISSING"
                            : incremental && "THREADS".equals(platform) && ex instanceof DriveMediaCenterService.MediaSignatureRejected
                            ? "MEDIA_SIGNATURE_MISMATCH" : null;
                    if (incremental && "THREADS".equals(platform) && "VIDEO".equals(media.expectedType())
                            && "VIDEO_DURATION_EXCEEDED".equals(reason)
                            && !Thread.currentThread().isInterrupted()) {
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                                "Company Sheet video duration blocked source={} row={} column={} reason={}",
                                source,row.rowNumber(),media.column(),reason);
                        return batch.durationBlocked(row.rowNumber());
                    }
                    if (reason != null) {
                        batch.invalid(row.rowNumber());
                        valid = false;
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                                "Company Sheet media row deferred source={} row={} column={} stage={} http={} reason={}",
                                source, row.rowNumber(), media.column(), stage, ex.status.value(), reason);
                        break;
                    }
                    if (incremental && "THREADS".equals(platform) && ex instanceof DriveMediaCenterService.MediaReadPending pending
                            && !Thread.currentThread().isInterrupted()) {
                        // Commit only fully verified rows; do not bind the failing row.
                        // Keep this row as the next cursor; do not overtake it.
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                                "Company Sheet media read deferred source={} row={} column={} stage={} http={} reason={}",
                                source, row.rowNumber(), media.column(), stage, ex.status.value(), pending.reason());
                        return batch.retryBefore(row.rowNumber());
                    }
                    if (incremental && "THREADS".equals(platform) && "VIDEO".equals(media.expectedType())
                            && "CONVERT".equals(stage) && ex instanceof DriveMediaCenterService.LocalVideoDeferred deferred
                            && !Thread.currentThread().isInterrupted()) {
                        // Discovery only: no row binding, no fake media mapping, no publish-order exception.
                        // Count a failed attachment as a failed whole row and keep scanning within the same budget.
                        batch.deferLocalVideo(row.rowNumber());
                        valid = false;
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                                "Company Sheet local video row deferred source={} row={} column={} stage={} reason={}",
                                source, row.rowNumber(), media.column(), stage, deferred.reason());
                        break;
                    }
                    if (incremental && "THREADS".equals(platform)
                            && ex instanceof com.socialhub.media.service.implement.ThreadsVideoNormalizer.Pending
                            && !Thread.currentThread().isInterrupted()) {
                        org.slf4j.LoggerFactory.getLogger(getClass()).info(
                                "Company Sheet video normalization pending source={} row={} column={}", source, row.rowNumber(), media.column());
                        return batch.retryBefore(row.rowNumber());
                    }
                    if (incremental && "THREADS".equals(platform) && "IMAGE".equals(media.expectedType())
                            && "CONVERT".equals(stage) && ex instanceof DriveMediaCenterService.ImagePreparationDeferred image
                            && !Thread.currentThread().isInterrupted()) {
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                                "Company Sheet image deferred source={} row={} column={} stage={} reason={} state={} retrySeconds={}",
                                source,row.rowNumber(),media.column(),image.stage(),image.reason(),image.state(),image.retrySeconds());
                        return batch.imageBlocked(row.rowNumber(),image.state());
                    }
                    if (incremental && "CONVERT".equals(stage) && ex instanceof DriveMediaCenterService.MediaUploadPending) {
                        // Stop provider work for this slice. Threads must retry this row
                        // before moving to a later row; retain legacy behavior elsewhere.
                        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                                "Company Sheet media upload deferred source={} row={} column={} http=503", source, row.rowNumber(), media.column());
                        return "THREADS".equals(platform)?batch.retryBefore(row.rowNumber()):batch.uploadFailed(row.rowNumber());
                    }
                    // Authorization, admission, mapping, stale source and other errors remain fail-closed.
                    org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                            "Company Sheet media failed source={} row={} column={} stage={} http={}",
                            source, row.rowNumber(), media.column(), stage, ex.status.value());
                    throw ex;
                }
            }
            if (valid) batch.ready(row.rowNumber());
        }
        var result = batch.complete();
        if (result.invalidRows() > 0 || result.localVideoDeferredRows() > 0)
            org.slf4j.LoggerFactory.getLogger(getClass()).info(
                "Company Sheet media preparation source={} selected={} invalid={} localVideoDeferred={} ready={}",
                source, rows.size(), result.invalidRows(), result.localVideoDeferredRows(), result.readyRows().size());
        return result;
    }

    static List<CompanySheetRows.Row> withoutBlockedMediaRows(List<CompanySheetRows.Row> rows, Set<Integer> blocked) {
        return rows.stream().filter(row -> !blocked.contains(row.rowNumber())).toList();
    }

    // Distinguish our row-local validation failure from unrelated HTTP 409 errors.
    private static final class RowMediaMismatch extends ApiException {
        private final String reason;

        private RowMediaMismatch(String reason) {
            super(HttpStatus.CONFLICT, "Media Drive phải là đúng một file ảnh/video khớp cột O:Y");
            this.reason = reason;
        }
    }

    static boolean mediaBudgetReached(int uploaded, long elapsedNanos) {
        return uploaded >= 5 || (uploaded > 0 && elapsedNanos > java.util.concurrent.TimeUnit.MINUTES.toNanos(2));
    }

    static void requireSingleMedia(DriveMediaCenterService.Result result, String expected) {
        if (result == null) throw conflict("Media Drive phải là đúng một file ảnh/video khớp cột O:Y");
        if (result.items().size() != 1) throw new RowMediaMismatch("MEDIA_COUNT_MISMATCH");
        if (!result.ignored().isEmpty()) throw new RowMediaMismatch("MEDIA_IGNORED_ENTRIES");
        var item = result.items().getFirst();
        if (!expected.equals(item.type())) throw new RowMediaMismatch("MEDIA_TYPE_MISMATCH");
        if (item.driveFileId() == null || item.driveFileId().isBlank())
            throw new RowMediaMismatch("MEDIA_FILE_ID_MISSING");
    }

    // Only called by the authorized live Threads dispatcher after a source mismatch.
    // Never detach/rebind the post or create an import/job. A failed refresh rolls
    // back the post, fingerprint and all media bindings together.
    boolean refreshUnclaimedThreadsDraft(CompanySheetDispatchGuard guard, CompanySheetDispatchGuard.Row old) {
        if (!"THREADS".equals(old.platform()) || !importEnabled("THREADS") || !slots.tryAcquire()) return false;
        try (var lease=MaintenanceGate.tryEnter()) {
            if (lease==null) return false;
            Runnable authorize=()->{
                if (!guard.draft(old.source(),old.number(),false).equals(old) || !refreshable(old))
                    throw conflict("SOURCE_CHANGED_OR_INVALID");
            };
            authorize.run();
            var candidate=guard.readRefreshCandidate(old);
            var row=candidate.row();
            requireRefreshUnique(old,row);
            var before=refreshMediaSnapshot(old.post(),false);
            // Reuse the same verified, bounded preparation path as discovery.
            var batch=prepareMediaBatch(old.workspace(),old.source(),List.of(row),true,"THREADS",authorize,()->{});
            if (!batch.readyRows().contains(row.rowNumber())) return false;
            authorize.run();
            List<com.socialhub.media.drive.DriveThreadsImportRules.Asset> assets=List.of();
            if (!row.media().isEmpty()) {
                var session=drive.beginThreadsSheetImport(old.workspace(),1);
                assets=session==null?CompanySheetDraftRefreshRules.directAssets(row):
                        session.resolveCompany(CompanySheetDraftRules.mediaCell(row),"",
                            CompanySheetDraftRules.explicitType(row),"THREADS");
            }
            final var verified=List.copyOf(assets);
            if (!CompanySheetDraftRefreshRules.assetsMatch(row,verified))
                throw conflict("SOURCE_CHANGED_OR_INVALID");
            // Re-read after potentially slow upload/normalization, before taking DB locks.
            if (!candidate.equals(guard.readRefreshCandidate(old))) throw conflict("SOURCE_CHANGED_OR_INVALID");
            return Boolean.TRUE.equals(tx.execute(st->{
                if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(hashtextextended(?,0))",
                        Boolean.class,"sheet-draft:"+old.workspace()))) throw busy();
                var locked=guard.draft(old.source(),old.number(),true);
                if (!locked.equals(old) || !refreshable(old)
                        || !before.equals(refreshMediaSnapshot(old.post(),true)))
                    throw conflict("SOURCE_CHANGED_OR_INVALID");
                requireRefreshUnique(old,row);
                if (db.update("""
                    UPDATE posts SET content=?,topic=? WHERE id=? AND workspace_id=? AND status='DRAFT'
                        AND approval_status='NOT_SUBMITTED' AND scheduled_at IS NULL
                    """,row.content(),row.topic(),old.post(),old.workspace())!=1)
                    throw conflict("SOURCE_CHANGED_OR_INVALID");
                db.update("DELETE FROM post_media WHERE post_id=?",old.post());
                boolean mapped=verified.stream().anyMatch(a->a.mappingKey()!=null);
                int order=0;
                for (var asset:verified) {
                    UUID media=UUID.randomUUID();
                    if (db.update("""
                        INSERT INTO post_media(id,post_id,source_url,public_url,media_type,display_order)
                        VALUES(?,?,?,?,?,?)
                        """,media,old.post(),asset.sourceUrl(),asset.publicUrl(),asset.type(),order++)!=1)
                        throw conflict("SOURCE_CHANGED_OR_INVALID");
                    if (mapped && db.update("""
                        INSERT INTO drive_import_media_bindings(post_media_id,workspace_id,source_ordinal,source_url,asset_key,media_type)
                        VALUES(?,?,?,?,?,?)
                        """,media,old.workspace(),asset.sourceOrdinal(),asset.sourceUrl(),asset.mappingKey(),asset.type())!=1)
                        throw conflict("SOURCE_CHANGED_OR_INVALID");
                }
                verifyMedia(old.workspace(),old.post(),row);
                if (db.update("""
                    UPDATE company_sheet_draft_rows SET fingerprint=?,subject=?
                    WHERE source_id=? AND source_row_number=? AND post_id=? AND fingerprint=? AND hold_reason IS NULL
                    """,CompanySheetDraftRules.bindingFingerprint(row,true),row.subject(),old.source(),old.number(),old.post(),old.fingerprint())!=1)
                    throw conflict("SOURCE_CHANGED_OR_INVALID");
                return true;
            }));
        } finally { slots.release(); }
    }

    private record RefreshMedia(UUID id,String source,String url,String type,int ordinal) {}
    private List<RefreshMedia> refreshMediaSnapshot(UUID post,boolean lock) {
        return db.query("""
            SELECT id,source_url,public_url,media_type,display_order FROM post_media
            WHERE post_id=? ORDER BY display_order,id
            """+(lock?" FOR UPDATE":""),(rs,n)->new RefreshMedia(rs.getObject(1,UUID.class),
                rs.getString(2),rs.getString(3),rs.getString(4),rs.getInt(5)),post);
    }

    private boolean refreshable(CompanySheetDispatchGuard.Row old) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM posts p JOIN company_sheet_draft_rows d ON d.post_id=p.id
                WHERE p.id=? AND p.workspace_id=? AND d.source_id=? AND d.source_row_number=?
                  AND p.status='DRAFT' AND p.approval_status='NOT_SUBMITTED' AND p.scheduled_at IS NULL
                  AND p.approved_at IS NULL AND p.approved_by IS NULL
                  AND p.source_row_number=d.source_row_number
                  AND EXISTS(SELECT 1 FROM excel_import_rows r WHERE r.post_id=p.id
                    AND r.import_id=p.import_id AND r.source_row_number=d.source_row_number)
                  AND (SELECT count(*) FROM excel_import_rows r WHERE r.post_id=p.id)=1
                  AND d.hold_reason IS NULL
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks t WHERE t.post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM post_approvals a WHERE a.post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM google_sheet_queue_rows q WHERE q.post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM fanpage_media_preparations f WHERE f.parent_post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM fanpage_media_parts f WHERE f.child_post_id=p.id)
                  AND NOT EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs j WHERE j.source_id=d.source_id AND j.source_row_number=d.source_row_number)
                  AND NOT EXISTS(SELECT 1 FROM company_sheet_group_tasks t WHERE t.source_id=d.source_id AND t.source_row_number=d.source_row_number)
                  AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback r WHERE r.source_id=d.source_id AND r.source_row_number=d.source_row_number)
                  AND NOT EXISTS(SELECT 1 FROM company_sheet_failure_writeback r WHERE r.source_id=d.source_id AND r.source_row_number=d.source_row_number))
            """,Boolean.class,old.post(),old.workspace(),old.source(),old.number()));
    }

    // Other managed rows, even already published, and unknown history are never
    // overwritten or reassigned. Reuse of media alone follows the existing rule.
    private void requireRefreshUnique(CompanySheetDispatchGuard.Row old,CompanySheetRows.Row row) {
        if (workspaceDuplicate(old.workspace(),old.source(),row,true,old.post())!=null
                || Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM company_sheet_draft_rows WHERE source_id=?
                        AND source_row_number<>? AND fingerprint=?)
                    """,Boolean.class,old.source(),old.number(),CompanySheetDraftRules.bindingFingerprint(row,true))))
            throw conflict("DRAFT_REFRESH_DUPLICATE");
    }

    private void verifyMedia(UUID w, UUID post, CompanySheetRows.Row row) {
        var stored = db.query("SELECT media_type,source_url,public_url FROM post_media WHERE post_id=? ORDER BY display_order,id",
                (rs, n) -> new StoredMedia(rs.getString(1), rs.getString(2), rs.getString(3)), post);
        var expected = CompanySheetDraftRules.expectedTypes(row);
        if (!stored.stream().map(StoredMedia::type).toList().equals(expected)
                || !stored.stream().map(StoredMedia::source).toList().equals(row.media().stream().map(CompanySheetRows.Media::sourceUrl).toList())
                || stored.stream().anyMatch(m -> m.publicUrl() == null || m.publicUrl().isBlank()))
            throw conflict("Media không khớp số lượng, thứ tự hoặc loại tại dòng " + row.rowNumber() + "; rollback");
        String media = CompanySheetDraftRules.mediaCell(row);
        if (DriveMediaCenterService.containsDrive(media, "") && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT public.drive_media_sheet_matches(?,string_to_array(?,chr(10))) AND EXISTS (
                  SELECT 1 FROM post_media m JOIN drive_import_media_bindings b ON b.post_media_id=m.id
                  WHERE m.post_id=? AND b.workspace_id=? AND b.asset_key IS NOT NULL)
                """, Boolean.class, post, media, post, w)))
            throw conflict("Thiếu mapping Drive tại dòng " + row.rowNumber() + "; rollback");
    }

    static MultipartFile workbook(UUID source, List<CompanySheetRows.Row> rows) {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = wb.createSheet(CompanySheetDraftRules.workbookTab(source));
            var header = sheet.createRow(0);
            String[] names = {"STT", "Nội dung", "Topic", "Ảnh 1", "Ảnh 2", "Ngày đăng", "Trạng thái", "link bài đã đăng", "Link Facebook", "Loại media"};
            for (int i = 0; i < names.length; i++) header.createCell(i).setCellValue(names[i]);
            for (var r : rows) {
                var x = sheet.createRow(r.rowNumber() - 1);
                x.createCell(1).setCellValue(r.content());
                x.createCell(2).setCellValue(r.topic());
                x.createCell(3).setCellValue(CompanySheetDraftRules.mediaCell(r));
                x.createCell(6).setCellValue("Chưa đăng");
                x.createCell(9).setCellValue(CompanySheetDraftRules.explicitType(r));
            }
            wb.write(out);
            return new MemoryFile("Company-" + source + ".xlsx", out.toByteArray());
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Không tạo được workbook nội bộ");
        }
    }

    private record MemoryFile(String originalFilename, byte[] bytes) implements MultipartFile {
        public String getName() {
            return "file";
        }

        public String getOriginalFilename() {
            return originalFilename;
        }

        public String getContentType() {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }

        public boolean isEmpty() {
            return bytes.length == 0;
        }

        public long getSize() {
            return bytes.length;
        }

        public byte[] getBytes() {
            return bytes.clone();
        }

        public InputStream getInputStream() {
            return new ByteArrayInputStream(bytes);
        }

        public void transferTo(File dest) throws IOException {
            Files.write(dest.toPath(), bytes);
        }
    }

    private static ApiException bad(String m) {
        return new ApiException(HttpStatus.BAD_REQUEST, m);
    }

    private static ApiException conflict(String m) {
        return new ApiException(HttpStatus.CONFLICT, m);
    }

    private static ApiException busy() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Đang bảo trì hoặc import bận; thử lại sau");
    }
}
