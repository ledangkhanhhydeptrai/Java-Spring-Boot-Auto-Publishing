package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.*;

/**
 * Workspace OWNER/ADMIN may connect their own account through an isolated provider Scope.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/group-automation/unipile-accounts/provisioning")
public class UnipileWorkspaceGrantController {
    private final AccessService access;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final UnipileAccountService accounts;
    private final String key, serviceKey, origin;

    public UnipileWorkspaceGrantController(AccessService access, JdbcTemplate db, PlatformTransactionManager tm,
                                           UnipileAccountService accounts, @Value("${UNIPILE_API_KEY:}") String key,
                                           @Value("${UNIPILE_SERVICE_KEY:${UNIPILE_API_KEY:}}") String serviceKey,
                                           @Value("${app.cors-origin}") String origin) {
        this.access = access;
        this.db = db;
        this.tx = new TransactionTemplate(tm);
        this.accounts = accounts;
        this.key = key;
        this.serviceKey = serviceKey;
        this.origin = origin;
    }

    public record Capability(boolean configured) {
    }

    public record Link(String link) {
    }

    public record Complete(String accountId, String state) {
    }

    @GetMapping
    public Capability capability(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return new Capability(!key.isBlank() && !serviceKey.isBlank());
    }

    private UnipileHostedApi api() {
        if (key.isBlank() || serviceKey.isBlank())
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Thiếu cấu hình API key/Service Key Unipile.");
        return new UnipileHostedApi(key, serviceKey);
    }

    private String scope(UUID w) {
        return tx.execute(s -> {
            access.admin(w);
            db.queryForObject("SELECT id FROM workspaces WHERE id=? FOR UPDATE", UUID.class, w);
            var existing = db.queryForList("SELECT scope_id FROM group_unipile_workspace_scopes WHERE workspace_id=?", String.class, w);
            if (!existing.isEmpty()) return existing.getFirst();
            String scope = api().createScope("socialhub-" + w);
            db.update("INSERT INTO group_unipile_workspace_scopes(workspace_id,scope_id) VALUES(?,?)", w, scope);
            return scope;
        });
    }

    private ApiException providerError(UnipileAccountDirectory.ProviderError e) {
        return new ApiException(HttpStatus.BAD_GATEWAY, "Unipile trả HTTP " + e.status + ". Kiểm tra quyền Service Key, API key cùng Application và Scope đang hoạt động. Không tự cấp tài khoản.");
    }

    private String returnUrl(UUID workspaceId, String state) {
        URI u = URI.create(origin);
        boolean local = "localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost());
        if (u.getHost() == null || u.getUserInfo() != null || u.getQuery() != null || u.getFragment() != null || !("https".equals(u.getScheme()) || (local && "http".equals(u.getScheme()))) || !(u.getPath().isEmpty() || "/".equals(u.getPath())))
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CORS origin phải là URL frontend HTTPS hoặc localhost.");
        return origin.replaceAll("/+$", "") + "/social-accounts?workspaceId=" + workspaceId + "&unipileConnect=" + state;
    }

    @PostMapping("/connect")
    public Link connect(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        UUID actor = access.userId();
        String state = UUID.randomUUID().toString();
        String back = returnUrl(workspaceId, state);
        try {
            String providerScope = scope(workspaceId);
            if (!api().activeScope(providerScope)) throw new ApiException(HttpStatus.CONFLICT, "Scope Unipile bị tắt.");
            String link = api().createLink(providerScope, back);
            db.update("DELETE FROM group_unipile_connect_sessions WHERE expires_at<now()");
            db.update("INSERT INTO group_unipile_connect_sessions(state,workspace_id,actor_id,expires_at) VALUES(?,?,?,now()+interval '15 minutes')", UUID.fromString(state), workspaceId, actor);
            return new Link(link);
        } catch (UnipileAccountDirectory.ProviderError e) {
            throw providerError(e);
        }
    }

    @PostMapping("/complete")
    public List<UnipileAccountService.AccountView> complete(@PathVariable UUID workspaceId, @RequestBody Complete r) {
        access.admin(workspaceId);
        if (r == null || !UnipileAccountDirectory.validId(r.accountId()) || r.state() == null)
            throw new ApiException(HttpStatus.BAD_REQUEST, "Thiếu kết quả kết nối Unipile.");
        UUID state;
        try {
            state = UUID.fromString(r.state());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Phiên kết nối không hợp lệ.");
        }
        UUID actor = access.userId();
        try {
            tx.executeWithoutResult(s -> {
                access.admin(workspaceId);
                var session = db.query("SELECT completed_account_id FROM group_unipile_connect_sessions WHERE state=? AND workspace_id=? AND actor_id=? AND expires_at>now() FOR UPDATE", (rs, n) -> rs.getString(1), state, workspaceId, actor);
                if (session.size() != 1)
                    throw new ApiException(HttpStatus.CONFLICT, "Phiên kết nối hết hạn hoặc không thuộc người dùng/Workspace này.");
                if (session.getFirst() != null && !session.getFirst().equals(r.accountId()))
                    throw new ApiException(HttpStatus.CONFLICT, "Phiên kết nối đã dùng cho tài khoản khác.");
                String expected = db.queryForObject("SELECT scope_id FROM group_unipile_workspace_scopes WHERE workspace_id=?", String.class, workspaceId);
                if (!api().activeScope(expected)) throw new ApiException(HttpStatus.CONFLICT, "Scope Unipile bị tắt.");
                var a = api().scopedAccount(r.accountId(), expected);
                if (!a.operational())
                    throw new ApiException(HttpStatus.CONFLICT, "Tài khoản chưa sẵn sàng hoặc đang bị khóa. Thử lại khi Unipile kết nối xong.");
                db.execute("LOCK TABLE group_unipile_accounts IN SHARE ROW EXCLUSIVE MODE");
                var existing = db.queryForList("SELECT workspace_id FROM group_unipile_accounts WHERE account_id=?", UUID.class, a.id());
                if (existing.stream().anyMatch(w -> !workspaceId.equals(w)))
                    throw new ApiException(HttpStatus.CONFLICT, "Tài khoản đã thuộc Workspace khác.");
                db.update("""
                        INSERT INTO group_unipile_accounts(workspace_id,account_id,display_name,provider_status,provider_locked,provider_scope_id)
                        VALUES(?,?,?,?,?,?) ON CONFLICT(workspace_id,account_id) DO UPDATE SET provider_scope_id=EXCLUDED.provider_scope_id,
                        display_name=EXCLUDED.display_name,provider_status=EXCLUDED.provider_status,provider_locked=EXCLUDED.provider_locked,checked_at=now()
                        """, workspaceId, a.id(), a.name(), a.status(), a.locked(), expected);
                db.update("UPDATE group_unipile_connect_sessions SET completed_account_id=? WHERE state=?", a.id(), state);
            });
            return accounts.list(workspaceId);
        } catch (UnipileAccountDirectory.ProviderError e) {
            throw providerError(e);
        }
    }
}
