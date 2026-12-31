package com.socialhub.threads;

import com.socialhub.security.AccessService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Local health snapshot only. Never contacts Meta, changes an account, or claims publishing work. */
@RestController
@RequestMapping("/api/threads/account-health")
public class ThreadsAccountProtectionController {
    private final JdbcTemplate db;
    private final AccessService access;
    private final ThreadsAppRegistry apps;

    public ThreadsAccountProtectionController(JdbcTemplate db, AccessService access, ThreadsAppRegistry apps) {
        this.db = db;
        this.access = access;
        this.apps = apps;
    }

    public record Account(UUID workspaceId, String workspaceName, UUID accountId, String displayName,
                          String brandName, String connectionStatus, String protectionState,
                          String incidentState, Integer httpStatus, String providerCode, String providerSubcode,
                          OffsetDateTime incidentAt, OffsetDateTime lastConnectedAt, OffsetDateTime tokenExpiresAt,
                          String appId, String appName) {}
    public record Snapshot(OffsetDateTime snapshotAt, List<Account> accounts) {}

    // OWNER/ADMIN only, identical scope to the existing alert endpoint. A token is never selected or returned.
    static final String ACCOUNTS_SQL = """
        SELECT w.id AS workspace_id, w.name AS workspace_name, a.id AS account_id, a.display_name,
               b.brand_name, a.status AS connection_status, a.threads_oauth_app_id,
               nullif(btrim(a.access_token_encrypted),'') IS NOT NULL AS has_token,
               a.token_expires_at, a.last_connected_at,
               h.state AS incident_state, h.http_status, h.provider_code, h.provider_subcode,
               h.changed_at AS incident_at
        FROM workspace_members m
        JOIN workspaces w ON w.id=m.workspace_id
        JOIN social_accounts a ON a.workspace_id=w.id AND a.platform='THREADS'
        LEFT JOIN threads_account_health_alerts h ON h.account_id=a.id
        LEFT JOIN LATERAL (
            SELECT string_agg(ba.brand_name, ', ' ORDER BY ba.brand_name) AS brand_name
            FROM company_sheet_brand_accounts ba WHERE ba.workspace_id=a.workspace_id
                AND ba.external_account_id=a.external_account_id
        ) b ON true
        WHERE m.user_id=? AND m.role IN ('OWNER','ADMIN')
        ORDER BY w.name, w.id, a.display_name, a.id
        """;

    @GetMapping("/protection")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot protection() {
        UUID actor = access.userId();
        OffsetDateTime now = db.queryForObject("SELECT transaction_timestamp()", OffsetDateTime.class);
        if (now == null) throw new IllegalStateException("Missing database snapshot time");
        var accounts = db.query(ACCOUNTS_SQL, (rs, n) -> {
            String status = rs.getString("connection_status");
            String incident = rs.getString("incident_state");
            var expiry = rs.getObject("token_expires_at", OffsetDateTime.class);
            var connected = rs.getObject("last_connected_at", OffsetDateTime.class);
            var changed = rs.getObject("incident_at", OffsetDateTime.class);
            String subcode = numeric(rs.getString("provider_subcode"));
            // Preserve the restriction even if the token expires or is reauthorized.
            String state = classify(status, rs.getBoolean("has_token"), expiry, incident, subcode, changed, connected, now);
            Issuer issuer = issuer(rs.getString("threads_oauth_app_id"), apps);
            return new Account(rs.getObject("workspace_id", UUID.class), rs.getString("workspace_name"),
                rs.getObject("account_id", UUID.class), rs.getString("display_name"), rs.getString("brand_name"),
                status, state, ThreadsAccountHealth.restrictedIncident(incident, subcode) ? "ACTIVITY_RESTRICTED" : incident,
                rs.getObject("http_status", Integer.class),
                numeric(rs.getString("provider_code")),
                subcode, changed, connected, expiry, issuer.appId(), issuer.appName());
        }, actor);
        return new Snapshot(now, List.copyOf(accounts));
    }

    // Stored OAuth provenance only. Never infer issuer from the legacy routing fallback.
    record Issuer(String appId, String appName) {}

    static Issuer issuer(String storedId, ThreadsAppRegistry apps) {
        if (storedId == null || !storedId.matches("[0-9]{1,64}")) return new Issuer(null, null);
        String name = apps.appName(storedId);
        return new Issuer(storedId, name == null || name.isBlank() ? null : name);
    }

    private static String numeric(String value) {
        return value != null && value.matches("[0-9]{1,20}") ? value : null;
    }

    /** Mirrors the current local authorization gate; an absence of incidents is not a live Meta health check. */
    static String classify(String status, boolean hasToken, OffsetDateTime expiry, String incident,
                           OffsetDateTime changed, OffsetDateTime connected, OffsetDateTime now) {
        return classify(status, hasToken, expiry, incident, null, changed, connected, now);
    }

    static String classify(String status, boolean hasToken, OffsetDateTime expiry, String incident, String subcode,
                           OffsetDateTime changed, OffsetDateTime connected, OffsetDateTime now) {
        if (ThreadsAccountHealth.restrictedIncident(incident, subcode)) return "ACTIVITY_RESTRICTED";
        if ("EXPIRED".equals(status)) return "TOKEN_EXPIRED";
        if (!"CONNECTED".equals(status)) return "NOT_CONNECTED";
        if (!hasToken) return "TOKEN_MISSING";
        if (expiry == null) return "TOKEN_EXPIRY_UNKNOWN";
        if (!expiry.isAfter(now)) return "TOKEN_EXPIRED";
        if ("AUTH_INVALID".equals(incident) || "ACCESS_DENIED".equals(incident)) {
            // Reauthorization alone never releases an incident. A verified recovery must clear it.
            if (changed != null && connected != null && connected.isAfter(changed)) return "REAUTH_PENDING";
            return incident;
        }
        if ("RECOVERED".equals(incident) && changed != null && connected != null && !changed.isBefore(connected))
            return "RECOVERED";
        if (incident != null && !"RECOVERED".equals(incident)) return "CHECK_REQUIRED";
        return "NO_ALERT";
    }
}
