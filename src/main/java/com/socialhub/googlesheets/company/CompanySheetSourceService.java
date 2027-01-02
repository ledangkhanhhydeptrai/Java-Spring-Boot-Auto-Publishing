package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Workspace-scoped source registry. Desired state is NOT a live worker command. */
@Service
public class CompanySheetSourceService {
    private static final String COLUMNS = "id, brand_name, spreadsheet_id, tab_gid, tab_name, priority, desired_enabled, created_at, updated_at, target_platform, facebook_group_id, republish_cycle, republish_expected_rows";
    private static final String TABLE = "public.company_sheet_sources";
    private static final RowMapper<Source> MAP = (rs, n) -> {
        String spreadsheetId = rs.getString("spreadsheet_id");
        int gid = rs.getInt("tab_gid");
        return new Source(rs.getObject("id", UUID.class), rs.getString("brand_name"), spreadsheetId,
                Integer.toString(gid), rs.getString("tab_name"), new CompanySheetSourceRules.Identity(spreadsheetId, gid).url(),
                rs.getInt("priority"), rs.getBoolean("desired_enabled"), false,
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class), rs.getString("target_platform"), rs.getObject("facebook_group_id", UUID.class), rs.getInt("republish_cycle"), rs.getObject("republish_expected_rows", Integer.class));
    };
    private final JdbcTemplate db;
    private final CompanySheetAuditService audit;
    public CompanySheetSourceService(JdbcTemplate db, CompanySheetAuditService audit) { this.db = db; this.audit = audit; }

    public record Source(UUID id, String brandName, String spreadsheetId, String gid, String tabName,
                         String spreadsheetUrl, int priority, boolean desiredEnabled, boolean dispatchIntegrated,
                         OffsetDateTime createdAt, OffsetDateTime updatedAt, String targetPlatform, UUID facebookGroupId, int republishCycle, Integer republishExpectedRows) {
        public Source(UUID id, String brandName, String spreadsheetId, String gid, String tabName, String spreadsheetUrl, int priority, boolean desiredEnabled, boolean dispatchIntegrated, OffsetDateTime createdAt, OffsetDateTime updatedAt, String targetPlatform, UUID facebookGroupId) {
            this(id,brandName,spreadsheetId,gid,tabName,spreadsheetUrl,priority,desiredEnabled,dispatchIntegrated,createdAt,updatedAt,targetPlatform,facebookGroupId,1,null);
        }
    }
    public record CreateRequest(String brandName, String spreadsheetUrl, Integer priority, String targetPlatform, UUID facebookGroupId) {
        public CreateRequest(String brandName, String spreadsheetUrl, Integer priority, String targetPlatform) { this(brandName, spreadsheetUrl, priority, targetPlatform, null); }
        public CreateRequest(String brandName, String spreadsheetUrl, Integer priority) { this(brandName, spreadsheetUrl, priority, null); }
    }
    public record AutomaticCreateRequest(String spreadsheetUrl, String targetPlatform, UUID facebookGroupId) {}
    public record MetadataRequest(String brandName, Integer priority) {}
    public record EnabledRequest(Boolean desiredEnabled) {}
    public record BatchResult(int changed, boolean desiredEnabled, boolean dispatchIntegrated) {}

    public List<Source> list(UUID workspace) {
        return list(workspace, null);
    }
    public List<Source> list(UUID workspace, String brand) {
        String filter = CompanySheetBrandFilter.normalize(brand);
        if (filter == null) {
            return List.copyOf(db.query("SELECT " + COLUMNS + " FROM " + TABLE
                    + " WHERE workspace_id=? AND archived_at IS NULL ORDER BY priority, created_at, id", MAP, workspace));
        }
        return List.copyOf(db.query("SELECT " + COLUMNS + " FROM " + TABLE
                + " WHERE workspace_id=? AND archived_at IS NULL AND brand_name=? ORDER BY priority, created_at, id", MAP, workspace, filter));
    }
    public Source get(UUID workspace, UUID id) {
        return one(db.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE workspace_id=? AND archived_at IS NULL AND id=?", MAP, workspace, id));
    }
    public Source create(UUID workspace, CreateRequest request) {
        return create(workspace, request, false);
    }
    public Source createAutomatic(UUID workspace, AutomaticCreateRequest request) {
        if (request == null || request.targetPlatform() == null || request.targetPlatform().isBlank())
            throw bad("Cần chọn nền tảng đăng bài");
        return create(workspace, new CreateRequest(null, request.spreadsheetUrl(), null,
                request.targetPlatform(), request.facebookGroupId()), true);
    }
    private Source create(UUID workspace, CreateRequest request, boolean automatic) {
        if (request == null) throw bad("Thiếu dữ liệu Brand/Sheet");
        final CompanySheetSourceRules.Identity identity;
        final String explicitName;
        final int explicitPriority;
        final String platform;
        final UUID group;
        try {
            identity = CompanySheetSourceRules.identity(request.spreadsheetUrl());
            explicitName = automatic ? null : CompanySheetSourceRules.brand(request.brandName());
            platform = CompanySheetSourceRules.platform(request.targetPlatform());
            group = CompanySheetSourceRules.groupDestination(platform, request.facebookGroupId());
            explicitPriority = request.priority() == null ? 100 : CompanySheetSourceRules.priority(request.priority());
        } catch (IllegalArgumentException e) { throw bad(e.getMessage()); }
        if (group != null && !Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM public.facebook_groups WHERE workspace_id=? AND id=?)", Boolean.class, workspace, group)))
            throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy Group trong workspace");
        // Validate access and the actual company A:Y header via Phase 1 before any insertion.
        // Never hold a DB lock during external Google requests.
        var page = audit.audit(workspace, new CompanySheetAuditService.Request(identity.url(), 2), "THREADS".equals(platform));
        if (!identity.spreadsheetId().equals(page.spreadsheetId()) || !Integer.toString(identity.gid()).equals(page.gid()))
            throw bad("Google Sheets trả về nguồn khác với nguồn yêu cầu");
        final String name;
        final int priority;
        if (automatic) {
            try { name = CompanySheetSourceRules.brand(audit.documentTitle(workspace, identity, page.tabName())); }
            catch (IllegalArgumentException e) { throw bad("Tên file Google Sheets không hợp lệ làm tên Brand (1–120 ký tự)."); }
            Integer maximum = db.queryForObject("SELECT MAX(priority) FROM " + TABLE
                    + " WHERE workspace_id=? AND archived_at IS NULL AND target_platform=?", Integer.class, workspace, platform);
            priority = CompanySheetSourceRules.automaticPriority(maximum);
        } else {
            name = explicitName;
            priority = explicitPriority;
        }
        var inserted = db.query("INSERT INTO " + TABLE
                + " (workspace_id,brand_name,spreadsheet_id,tab_gid,tab_name,priority,target_platform,facebook_group_id) VALUES (?,?,?,?,?,?,?,?)"
                + " ON CONFLICT (workspace_id,spreadsheet_id,tab_gid) WHERE archived_at IS NULL DO NOTHING RETURNING " + COLUMNS,
                MAP, workspace, name, identity.spreadsheetId(), identity.gid(), page.tabName(), priority, platform, group);
        if (inserted.isEmpty()) throw new ApiException(HttpStatus.CONFLICT, "Tab này đã được đăng ký trong workspace");
        return one(inserted);
    }
    @org.springframework.transaction.annotation.Transactional
    public Source updateMetadata(UUID workspace, UUID id, MetadataRequest request) {
        if (request == null) throw bad("Thiếu thông tin Brand");
        final String name;
        final int priority;
        try { name = CompanySheetSourceRules.brand(request.brandName()); priority = CompanySheetSourceRules.priority(request.priority()); }
        catch (IllegalArgumentException e) { throw bad(e.getMessage()); }
        // Serialize Brand renames with account assignment. Priority changes stay available.
        db.query("SELECT id FROM workspaces WHERE id=? FOR NO KEY UPDATE",(rs,n)->rs.getObject(1,UUID.class),workspace);
        Source existing=one(db.query("SELECT "+COLUMNS+" FROM "+TABLE+" WHERE workspace_id=? AND archived_at IS NULL AND id=? FOR UPDATE",MAP,workspace,id));
        if("THREADS".equals(existing.targetPlatform()) && !existing.brandName().equals(name)
            && CompanySheetBrandAccounts.configured(db,id))
            throw new ApiException(HttpStatus.CONFLICT,"Workspace đã dùng nhóm tài khoản riêng; chưa hỗ trợ đổi tên Brand Threads");
        // Source identity is immutable. Do not replace an old tab with a different tab.
        return one(db.query("UPDATE " + TABLE + " SET brand_name=?,priority=?,updated_at=now()"
                + " WHERE workspace_id=? AND archived_at IS NULL AND id=? RETURNING " + COLUMNS, MAP, name, priority, workspace, id));
    }
    public Source setEnabled(UUID workspace, UUID id, EnabledRequest request) {
        boolean enabled = requireEnabled(request);
        return one(db.query("UPDATE " + TABLE + " SET desired_enabled=?,"
                + " updated_at=CASE WHEN desired_enabled IS DISTINCT FROM ? THEN now() ELSE updated_at END"
                + " WHERE workspace_id=? AND archived_at IS NULL AND id=? RETURNING " + COLUMNS, MAP, enabled, enabled, workspace, id));
    }
    public BatchResult setAllEnabled(UUID workspace, EnabledRequest request) {
        boolean enabled = requireEnabled(request);
        int changed = db.update("UPDATE " + TABLE + " SET desired_enabled=?,updated_at=now()"
                + " WHERE workspace_id=? AND archived_at IS NULL AND desired_enabled IS DISTINCT FROM ?", enabled, workspace, enabled);
        return new BatchResult(changed, enabled, false);
    }
    public CompanySheetAuditService.Page auditSource(UUID workspace, UUID id, Integer startRow) {
        return auditSource(workspace,id,startRow,false);
    }
    CompanySheetAuditService.Page auditSource(UUID workspace, UUID id, Integer startRow, boolean orderedHead) {
        Source source = get(workspace, id);
        boolean threads="THREADS".equals(source.targetPlatform());
        return audit.audit(workspace, new CompanySheetAuditService.Request(source.spreadsheetUrl(), startRow), threads, orderedHead && threads);
    }
    Integer nextApprovedRow(UUID workspace,UUID id,int start) {
        var source=get(workspace,id);
        var rows=audit.approvalRows(workspace,source.spreadsheetUrl(),source.gid(),source.tabName());
        Integer next=CompanySheetDiscoveryRules.nextApprovedRow(rows,start);
        CompanySheetApprovalSnapshot.observe(workspace,id,rows);
        return next;
    }
    /** Fresh live prefix, not the informational approval-count cache. */
    Integer earlierUnboundApproval(UUID workspace,UUID id,int beforeRow,java.util.Set<Integer> previouslyBound) {
        var source=get(workspace,id);
        if(!"THREADS".equals(source.targetPlatform()) || beforeRow<=2) return null;
        var prefix=audit.orderPrefix(workspace,source.spreadsheetUrl(),source.gid(),source.tabName(),beforeRow);
        return CompanySheetOrderedRows.earlierUnboundApproval(prefix,beforeRow,previouslyBound);
    }
    /** Statistics only; never used as a dispatch or import authorization. */
    void refreshApprovalCounts(UUID workspace,UUID id) {
        if(!CompanySheetApprovalSnapshot.reserveRefresh(workspace,id)) return;
        var source=get(workspace,id);
        var rows=audit.approvalRows(workspace,source.spreadsheetUrl(),source.gid(),source.tabName());
        CompanySheetApprovalSnapshot.observe(workspace,id,rows);
    }
    private static boolean requireEnabled(EnabledRequest request) {
        try { return CompanySheetSourceRules.enabled(request == null ? null : request.desiredEnabled()); }
        catch (IllegalArgumentException e) { throw bad(e.getMessage()); }
    }
    private static Source one(List<Source> rows) {
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy Sheet trong workspace");
        if (rows.size() != 1) throw new IllegalStateException("Company Sheet source identity is not unique");
        return rows.getFirst();
    }
    private static ApiException bad(String message) { return new ApiException(HttpStatus.BAD_REQUEST, message); }
}
