package com.socialhub.threads;

import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Admin-scoped snapshot. No remote calls, no secrets, no job/account mutation. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/threads-app-health")
public class ThreadsAppAvailabilityController {
    private final AccessService access;
    private final SocialAccountRepository accounts;
    private final ThreadsAppRegistry apps;
    private final ThreadsAppAvailability availability;

    public ThreadsAppAvailabilityController(AccessService access, SocialAccountRepository accounts,
                                            ThreadsAppRegistry apps, ThreadsAppAvailability availability) {
        this.access=access; this.accounts=accounts; this.apps=apps; this.availability=availability;
    }
    public record Account(UUID accountId, String displayName, String appId, boolean provenIssuer,
                          String appHealth, Instant checkedAt, String grantHealth, Instant grantCheckedAt,
                          boolean appHealthGateOpen, boolean workerRunning, Instant workerLastCycleAt,
                          String grantOutcome, Integer grantHttp, Integer providerCode, Integer providerSubcode,
                          Instant appLastCycleAt, String appName, boolean publishingEligible, String eligibilityReason, boolean canReconnect) {}
    @GetMapping
    public List<Account> snapshot(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return accounts.findByWorkspaceIdAndPlatform(workspaceId,"THREADS").stream().map(a->{
            var observation=availability.status(a.threadsOauthAppId);
            var grant=availability.grantStatus(a);
            var diagnostic=availability.grantDiagnostic(a);
            var eligibility=availability.eligibility(workspaceId,a);
            return new Account(a.id,a.displayName,eligibility.appId(),
                    eligibility.provenIssuer(),observation.state().name(),observation.checkedAt(),
                    grant.state().name(),grant.checkedAt(),eligibility.eligible(),availability.isRunning(),availability.lastCycleAt(),
                    diagnostic==null?null:diagnostic.outcome().name(),
                    diagnostic==null?null:diagnostic.http(),diagnostic==null?null:diagnostic.code(),
                    diagnostic==null?null:diagnostic.subcode(),availability.lastCycleAt(a.threadsOauthAppId),eligibility.appName(),eligibility.eligible(),eligibility.reason(),eligibility.canReconnect());
        }).toList();
    }

    public record ConnectOption(String appKey, String appId, String decision, boolean canStartOAuth, String appName, String appHealth) {}
    public record ConnectOptions(String defaultAppKey, int threadsAccountCount,
                                 long unprovenIssuerCount, List<ConnectOption> apps) {}

    /** Read-only new-connection options, not approval for migration or posting. */
    @GetMapping("/connect-options")
    public ConnectOptions connectOptions(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        var rows=accounts.findByWorkspaceIdAndPlatform(workspaceId,"THREADS");
        var options=List.of("primary","secondary").stream().map(key->{
            var app=apps.forNewGrant(key).orElse(null);
            if (app==null) return new ConnectOption(key,null,"APP_NOT_CONFIGURED",false,null,"UNKNOWN");
            if (apps.isQuarantined(app.id())) return new ConnectOption(key,app.id(),"APP_QUARANTINED",false,apps.appName(app.id()),"QUARANTINED");
            if (!apps.workspaceAllowsNewGrant(workspaceId,rows,app.id()))
                return new ConnectOption(key,app.id(),"WORKSPACE_ISSUER_CONFLICT",false,apps.appName(app.id()),availability.status(app.id()).state().name());
            return new ConnectOption(key,app.id(),apps.workspaceAllows(rows,app.id())
                    ? "READY_FOR_OAUTH" : "READY_FOR_APPROVED_NEW_GRANT",true,apps.appName(app.id()),availability.status(app.id()).state().name());
        }).toList();
        return new ConnectOptions("primary",rows.size(),
                rows.stream().filter(a->a.threadsOauthAppId==null).count(),options);
    }

    public record ReconnectPlan(UUID accountId, String displayName, String sourceAppId,
                                boolean sourceIssuerProven, String targetAppId, String decision,
                                String sourceGrantHealth, String grantOutcome,
                                Integer providerCode, Integer providerSubcode,
                                boolean crossAppIdentityVerified, boolean automaticSwitchAllowed) {}

    /** A plan cannot authorize transfer. No remote calls, tokens, or DB writes. */
    @GetMapping("/reconnect-plan")
    public List<ReconnectPlan> reconnectPlan(@PathVariable UUID workspaceId,
            @RequestParam(defaultValue="primary") String appKey) {
        access.admin(workspaceId);
        var requested=apps.forNewGrant(appKey).orElse(null);
        return accounts.findByWorkspaceIdAndPlatform(workspaceId,"THREADS").stream().map(a->{
            var source=apps.forAccount(a).orElse(null);
            var diagnostic=availability.grantDiagnostic(a);
            String decision=requested==null ? "TARGET_APP_UNAVAILABLE"
                    : apps.isQuarantined(requested.id()) ? "TARGET_APP_QUARANTINED"
                    : source==null ? "SOURCE_ISSUER_UNRESOLVED"
                    : apps.isQuarantined(source.id()) ? "SOURCE_APP_QUARANTINED"
                    : source.id().equals(requested.id()) ? "SAME_APP_REAUTHORIZATION"
                    : "CROSS_APP_IDENTITY_REVIEW_REQUIRED";
            return new ReconnectPlan(a.id,a.displayName,source==null?null:source.id(),
                    a.threadsOauthAppId!=null,requested==null?null:requested.id(),decision,
                    availability.grantStatus(a).state().name(),
                    diagnostic==null?null:diagnostic.outcome().name(),
                    diagnostic==null?null:diagnostic.code(),diagnostic==null?null:diagnostic.subcode(),
                    false,false);
        }).toList();
    }
}
