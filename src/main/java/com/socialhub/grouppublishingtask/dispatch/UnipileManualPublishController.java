package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.security.AccessService;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/group-automation/unipile-accounts/manual-publish")
public class UnipileManualPublishController {
    private final AccessService access;
    private final UnipileManualPublishService service;
    public UnipileManualPublishController(AccessService access,UnipileManualPublishService service) { this.access=access; this.service=service; }
    public record Request(UUID groupId,UUID taskId,String sha256,boolean confirmed) {}
    @GetMapping public UnipileManualPublishService.Config config(@PathVariable UUID workspaceId) {
        access.admin(workspaceId); return service.config(workspaceId);
    }
    @GetMapping("/recent") public List<UnipileManualPublishService.Recent> recent(@PathVariable UUID workspaceId,@RequestParam UUID groupId) {
        access.admin(workspaceId); return service.recent(workspaceId,groupId);
    }
    @PostMapping public UnipileManualPublishService.Result publish(@PathVariable UUID workspaceId,@RequestBody Request r) {
        access.admin(workspaceId); return service.publish(workspaceId,r.groupId(),r.taskId(),r.sha256(),r.confirmed());
    }
}
