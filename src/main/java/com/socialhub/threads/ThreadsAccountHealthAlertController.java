package com.socialhub.threads;

import com.socialhub.security.AccessService;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/**
 * Read-only, workspace OWNER/ADMIN scoped, no credentials returned.
 */
@RestController
@RequestMapping("/api/threads/account-health")
public class ThreadsAccountHealthAlertController {
    private final JdbcTemplate db;
    private final AccessService access;
    private final ThreadsRestrictionRecoveryService recovery;
    private final ThreadsAppRegistry apps;

    public ThreadsAccountHealthAlertController(JdbcTemplate db, AccessService access, ThreadsRestrictionRecoveryService recovery, ThreadsAppRegistry apps) {
        this.db = db;
        this.access = access;
        this.recovery = recovery;
        this.apps = apps;
    }

    public record Alert(UUID workspaceId, String workspaceName, UUID accountId, String displayName,
                        String state, Integer httpStatus, String providerCode, String providerSubcode,
                        OffsetDateTime changedAt, String appId, String appName) {
    }

    public record RecoveryRequest(
            UUID workspaceId,
            UUID accountId,
            OffsetDateTime expectedIncidentAt,
            boolean restrictionLiftedConfirmed,
            String evidence
    ) {
    }

    @PostMapping("/restriction-recovery")
    public ThreadsRestrictionRecoveryService.RecoveryResult
    recoverRestriction(@RequestBody RecoveryRequest request) {

        return recovery.recover(
                request.workspaceId(),
                request.accountId(),
                request.expectedIncidentAt(),
                request.restrictionLiftedConfirmed(),
                request.evidence()
        );
    }

    @GetMapping("/alerts")
    public List<Alert> alerts() {
        return db.query("""
                WITH scoped AS (
                    SELECT w.id AS workspace_id,w.name AS workspace_name,a.id AS account_id,a.display_name,a.threads_oauth_app_id,
                        CASE WHEN h.state='ACCESS_DENIED' AND h.provider_subcode='2207051' THEN 'ACTIVITY_RESTRICTED'
                             WHEN nullif(btrim(a.access_token_encrypted),'') IS NULL THEN 'TOKEN_MISSING'
                             WHEN (a.token_expires_at IS NULL OR a.token_expires_at<=now()) THEN 'TOKEN_EXPIRED'
                             ELSE h.state END AS state,
                        CASE WHEN h.state='ACCESS_DENIED' AND h.provider_subcode='2207051' THEN h.http_status
                             WHEN nullif(btrim(a.access_token_encrypted),'') IS NULL OR a.token_expires_at IS NULL OR a.token_expires_at<=now()
                             THEN NULL ELSE h.http_status END AS http_status,
                        h.provider_code,h.provider_subcode,
                        CASE WHEN h.state='ACCESS_DENIED' AND h.provider_subcode='2207051' THEN h.changed_at
                             WHEN nullif(btrim(a.access_token_encrypted),'') IS NULL THEN a.last_connected_at
                             WHEN (a.token_expires_at IS NULL OR a.token_expires_at<=now()) THEN a.token_expires_at ELSE h.changed_at END AS changed_at
                    FROM workspace_members m JOIN workspaces w ON w.id=m.workspace_id
                    JOIN social_accounts a ON a.workspace_id=w.id
                    LEFT JOIN threads_account_health_alerts h ON h.account_id=a.id
                    WHERE m.user_id=? AND m.role IN ('OWNER','ADMIN') AND a.platform='THREADS' AND a.status='CONNECTED'
                ) SELECT * FROM scoped WHERE state IN ('AUTH_INVALID','ACCESS_DENIED','ACTIVITY_RESTRICTED','TOKEN_EXPIRED','TOKEN_MISSING')
                    OR (state='RECOVERED' AND changed_at>=now()-interval '24 hours')
                ORDER BY CASE WHEN state='RECOVERED' THEN 1 ELSE 0 END, changed_at DESC NULLS LAST, account_id
                """, (rs, n) -> {
            var issuer = ThreadsAccountProtectionController.issuer(rs.getString("threads_oauth_app_id"), apps);
            return new Alert(rs.getObject("workspace_id", UUID.class), rs.getString("workspace_name"),
                rs.getObject("account_id", UUID.class), rs.getString("display_name"), rs.getString("state"),
                rs.getObject("http_status", Integer.class), rs.getString("provider_code"), rs.getString("provider_subcode"),
                rs.getObject("changed_at", OffsetDateTime.class), issuer.appId(), issuer.appName());
        }, access.userId());
    }
}
