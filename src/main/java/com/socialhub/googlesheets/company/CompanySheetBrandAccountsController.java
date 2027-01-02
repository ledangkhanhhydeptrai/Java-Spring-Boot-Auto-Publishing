package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import com.socialhub.threads.ThreadsAppAvailability;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/brand-accounts")
public class CompanySheetBrandAccountsController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccessService access;
    private final CompanySheetAccountMapping mapping;
    private final ThreadsAppAvailability availability;
    private final SocialAccountRepository socialAccounts;

    public CompanySheetBrandAccountsController(JdbcTemplate db, TransactionTemplate tx, AccessService access,
                                               CompanySheetAccountMapping mapping, ThreadsAppAvailability availability, SocialAccountRepository socialAccounts) {
        this.db = db;
        this.tx = tx;
        this.access = access;
        this.mapping = mapping;
        this.availability=availability; this.socialAccounts=socialAccounts;
    }

    public record Account(UUID id, String name, boolean connectionReady, String assignedBrand, List<String> assignedBrands, String appId, String appName, boolean provenIssuer, String eligibilityReason) {
    }

    public record Current(String brand, boolean isolationActive, boolean poolMode, boolean allPaused,
                          boolean brandPaused,
                          List<Account> accounts, List<String> reservedIdentities) {
    }

    public record Request(String expectedBrand, List<UUID> accountIds, List<String> expectedReservedIdentities,
                          boolean confirmAuthorized) {
    }

    private String brand(UUID workspace, UUID source) {
        var names = db.query("""
                SELECT brand_name FROM company_sheet_sources WHERE id=? AND workspace_id=? AND archived_at IS NULL AND target_platform='THREADS'
                """, (r, n) -> r.getString(1), source, workspace);
        if (names.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Không tìm thấy nguồn Threads");
        return names.getFirst();
    }

    // Null scope is required only for the first activation, which changes the whole workspace.
    static final String ACTIVE_SQL = """
            SELECT EXISTS(SELECT 1 FROM company_sheet_sources s LEFT JOIN company_sheet_dispatch_status l ON l.source_id=s.id
               WHERE s.workspace_id=? AND s.target_platform='THREADS'
                 AND (CAST(? AS text) IS NULL OR s.brand_name=?)
                 AND (s.desired_enabled OR coalesce(l.live_enabled,false)))
            """;
    static final String PROCESSING_SQL = """
            SELECT EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m JOIN company_sheet_sources s ON s.id=m.source_id
              JOIN publishing_jobs j ON j.id=m.job_id WHERE s.workspace_id=? AND s.target_platform='THREADS'
              AND (CAST(? AS text) IS NULL OR s.brand_name=?) AND j.status='PROCESSING')
            """;

    private boolean paused(UUID workspace, String scope) {
        return !Boolean.TRUE.equals(db.queryForObject(ACTIVE_SQL, Boolean.class, workspace, scope, scope));
    }

    static String saveScope(boolean isolationActive, String brand) {
        return isolationActive ? Objects.requireNonNull(brand) : null;
    }

    private List<String> reserved(UUID w, String name) {
        return db.queryForList("""
                SELECT external_account_id FROM company_sheet_brand_accounts WHERE workspace_id=? AND brand_name=?
                ORDER BY external_account_id
                """, String.class, w, name);
    }

    private Current current(UUID w, UUID source, String name) {
        var accounts = db.query("""
                SELECT a.id,coalesce(nullif(btrim(a.display_name),''),a.external_account_id),
                  coalesce(a.status='CONNECTED' AND a.token_expires_at>now()
                    AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL AND a.external_account_id ~ '^[0-9]+$'
                    AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                      AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')),false),
                  CASE WHEN ? = ANY(ba.brands) THEN ? ELSE NULL END,
                  ba.brands
                FROM social_accounts a CROSS JOIN LATERAL (
                  SELECT ARRAY(SELECT b.brand_name::text FROM company_sheet_brand_accounts b
                    WHERE b.workspace_id=a.workspace_id AND b.external_account_id=a.external_account_id
                    ORDER BY b.brand_name) AS brands
                ) ba
                WHERE a.workspace_id=? AND a.platform='THREADS' ORDER BY a.display_name,a.id
                """, (r, n) -> new Account(r.getObject(1, UUID.class), r.getString(2), r.getBoolean(3), r.getString(4), List.of((String[]) r.getArray(5).getArray()),null,null,false,"ACCOUNT_HELD"), name, name, w);
        var byId=new HashMap<UUID,ThreadsAppAvailability.Eligibility>();
        for(var a:socialAccounts.findByWorkspaceIdAndPlatform(w,"THREADS")) byId.put(a.id,availability.eligibility(w,a));
        accounts=accounts.stream().map(a->{
            var e=byId.get(a.id());
            if(e==null) return a;
            boolean ready=a.connectionReady() && e.eligible();
            return new Account(a.id(),a.name(),ready,a.assignedBrand(),a.assignedBrands(),e.appId(),e.appName(),e.provenIssuer(),
                    ready?"ELIGIBLE":e.eligible()?"ACCOUNT_HELD":e.reason());
        }).toList();
        return new Current(name, CompanySheetBrandAccounts.configured(db, source),
                mapping.accountSource(w) == CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL,
                paused(w, null), paused(w, name), List.copyOf(accounts), List.copyOf(reserved(w, name)));
    }

    @GetMapping
    public Current get(@PathVariable("workspaceId") UUID w, @PathVariable("sourceId") UUID source) {
        access.admin(w);
        return current(w, source, brand(w, source));
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    public record RandomRequest(
            String expectedBrand,
            List<UUID> accountIds,
            Integer count
    ) {
    }

    public record RandomResult(
            List<UUID> accountIds,
            int eligibleCount
    ) {
    }

    @PostMapping("/random")
    public RandomResult random(
            @PathVariable("workspaceId") UUID w,
            @PathVariable("sourceId") UUID source,
            @RequestBody RandomRequest request
    ) {
        access.admin(w);

        if (request == null
                || request.expectedBrand() == null
                || request.accountIds() == null
                || request.accountIds().isEmpty()
                || request.count() == null
                || request.count() < 1
                || request.count() > request.accountIds().size()
                || request.accountIds().stream().anyMatch(Objects::isNull)
                || new HashSet<>(request.accountIds()).size()
                != request.accountIds().size()) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Danh sách hoặc số lượng tài khoản không hợp lệ"
            );
        }

        String name = brand(w, source);

        if (!name.equals(request.expectedBrand())) {
            throw conflict("Brand đã thay đổi; tải lại");
        }

        Current snapshot = current(w, source, name);

        if (!snapshot.poolMode()) {
            throw conflict(
                    "Chỉ hỗ trợ Workspace đã xác nhận dùng Tài khoản MXH"
            );
        }

        Map<UUID, Account> accounts = new HashMap<>();

        for (Account account : snapshot.accounts()) {
            accounts.put(account.id(), account);
        }

        List<UUID> eligible = new ArrayList<>();
        Set<String> identities = new HashSet<>();

        for (UUID id : request.accountIds()) {
            Account account = accounts.get(id);

            if (account == null
                    || !account.connectionReady()) {

                throw conflict(
                        "Tài khoản không khả dụng"
                );
            }

            List<String> externalIds = db.queryForList("""
                    SELECT external_account_id
                    FROM social_accounts
                    WHERE id = ?
                      AND workspace_id = ?
                      AND platform = 'THREADS'
                      AND external_account_id ~ '^[0-9]+$'
                    """, String.class, id, w);

            if (externalIds.size() != 1
                    || !identities.add(externalIds.getFirst())) {

                throw conflict(
                        "Danh sách chứa tài khoản Threads trùng hoặc không hợp lệ"
                );
            }

            eligible.add(id);
        }

        int eligibleCount = eligible.size();

        Collections.shuffle(
                eligible,
                java.util.concurrent.ThreadLocalRandom.current()
        );

        return new RandomResult(
                List.copyOf(eligible.subList(0, request.count())),
                eligibleCount
        );
    }

    static boolean pendingConflicts(boolean configured, String brand, Set<String> selected,
                                    String jobBrand, String identity) {
        // First activation changes the whole workspace from unrestricted to explicit assignments.
        // Later saves only change the selected brand; other brands retain their own assignments.
        return brand.equals(jobBrand) ? !selected.contains(identity) : !configured;
    }

    @PutMapping
    public Current save(@PathVariable("workspaceId") UUID w, @PathVariable("sourceId") UUID source, @RequestBody Request request) {
        access.admin(w);
        if (request == null || !request.confirmAuthorized() || request.accountIds() == null || request.accountIds().isEmpty()
                || request.accountIds().stream().anyMatch(Objects::isNull) || request.expectedReservedIdentities() == null
                || new HashSet<>(request.accountIds()).size() != request.accountIds().size())
            throw new ApiException(HttpStatus.BAD_REQUEST, "Chọn ít nhất một tài khoản được cấp quyền cho Brand và xác nhận");
        try (var lease = MaintenanceGate.tryEnter()) {
            if (lease == null) throw conflict("Đang bảo trì");
            return Objects.requireNonNull(tx.execute(st -> {
                access.admin(w);
                // Same workspace -> source lock order as enable/pause. Wait for in-flight source transactions.
                if (db.query("SELECT id FROM workspaces WHERE id=? FOR NO KEY UPDATE", (r, n) -> r.getObject(1, UUID.class), w).size() != 1)
                    throw conflict("Workspace không tồn tại");
                db.query("SELECT id FROM company_sheet_sources WHERE workspace_id=? ORDER BY id FOR UPDATE", (r, n) -> r.getObject(1, UUID.class), w);
                String name = brand(w, source);
                if (!name.equals(request.expectedBrand())) throw conflict("Brand đã thay đổi; tải lại");
                if (mapping.accountSource(w) != CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL)
                    throw conflict("Chỉ hỗ trợ Workspace đã xác nhận dùng Tài khoản MXH");
                boolean isolationActive = CompanySheetBrandAccounts.configured(db, source);
                String scope = saveScope(isolationActive, name);
                if (!paused(w, scope)) throw conflict(isolationActive
                        ? "Tạm dừng tất cả Sheet Threads của Brand này trước khi lưu nhóm"
                        : "Lần đầu bật phân bổ riêng phải tạm dừng toàn bộ Brand Threads");
                if (!reserved(w, name).equals(request.expectedReservedIdentities()))
                    throw conflict("Nhóm đã thay đổi; tải lại");
                if (Boolean.TRUE.equals(db.queryForObject(PROCESSING_SQL, Boolean.class, w, scope, scope)))
                    throw conflict(isolationActive
                            ? "Brand này còn bài đang xử lý, hãy đợi hoàn tất"
                            : "Workspace còn bài đang xử lý, hãy đợi hoàn tất trước khi bật phân bổ riêng");
                var selected = new LinkedHashSet<String>();
                for (UUID id : request.accountIds()) {
                    var identities = db.query("""
                            SELECT a.external_account_id FROM social_accounts a WHERE a.id=? AND a.workspace_id=?
                              AND a.platform='THREADS' AND a.external_account_id ~ '^[0-9]+$'
                            FOR UPDATE OF a
                            """, (r, n) -> r.getString(1), id, w);
                    if (identities.size() != 1 || !availability.eligibleForAllocation(w,id) || !selected.add(identities.getFirst()))
                        throw conflict("Tài khoản không khả dụng");
                }
                // Retain blocked or missing existing mappings exactly as stored. Never
                // require the operator to reselect an ineligible identity or silently delete it.
                var previous=reserved(w,name);
                for(String external:previous) {
                    var ids=db.query("SELECT id FROM social_accounts WHERE workspace_id=? AND platform='THREADS' AND external_account_id=? FOR UPDATE",
                            (r,n)->r.getObject(1,UUID.class),w,external);
                    if(ids.size()!=1 || !availability.eligibleForAllocation(w,ids.getFirst())) selected.add(external);
                }
                // Pending and ambiguous jobs remain bound to their original account. Never rewrite them here.
                var pending = db.query("""
                        SELECT s.brand_name,a.external_account_id FROM company_sheet_dispatch_jobs m
                          JOIN company_sheet_sources s ON s.id=m.source_id JOIN publishing_jobs j ON j.id=m.job_id
                          JOIN social_accounts a ON a.id=j.social_account_id
                        WHERE s.workspace_id=? AND s.target_platform='THREADS'
                          AND j.status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW')
                        """, (r, n) -> Map.entry(r.getString(1), r.getString(2)), w);
                for (var job : pending) {
                    if (pendingConflicts(isolationActive, name, selected, job.getKey(), job.getValue()))
                        throw conflict("Có job chưa hoàn tất xung đột nhóm tài khoản; đối soát hoặc hoàn tất trước");
                }
                for(String external:previous) if(!selected.contains(external))
                    db.update("DELETE FROM company_sheet_brand_accounts WHERE workspace_id=? AND brand_name=? AND external_account_id=?",w,name,external);
                for (String external : selected) if(!previous.contains(external))
                    db.update("INSERT INTO company_sheet_brand_accounts(workspace_id,brand_name,external_account_id,assigned_by) VALUES(?,?,?,?)",
                            w, name, external, access.userId());
                return current(w, source, name);
            }));
        }
    }
}
