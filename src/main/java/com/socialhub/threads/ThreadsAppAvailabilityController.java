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
                          boolean appHealthGateOpen, boolean workerRunning, Instant workerLastCycleAt) {}
    @GetMapping
    public List<Account> snapshot(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return accounts.findByWorkspaceIdAndPlatform(workspaceId,"THREADS").stream().map(a->{
            var observation=availability.status(a.threadsOauthAppId);
            var grant=availability.grantStatus(a);
            return new Account(a.id,a.displayName,apps.forAccount(a).map(ThreadsAppRegistry.App::id).orElse(null),
                    a.threadsOauthAppId!=null,observation.state().name(),observation.checkedAt(),
                    grant.state().name(),grant.checkedAt(),availability.allows(a),availability.isRunning(),availability.lastCycleAt());
        }).toList();
    }
}
