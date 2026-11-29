package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.security.AccessService;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/group-automation/unipile-accounts")
public class UnipileAccountController {
    private final AccessService access; private final UnipileAccountService service;
    public UnipileAccountController(AccessService access,UnipileAccountService service) { this.access=access;this.service=service; }
    public record BindRequest(UUID groupId,UUID taskId,String accountId,String sha256) {}
    public record PauseRequest(boolean paused) {}
    @GetMapping public List<UnipileAccountService.AccountView> list(@PathVariable UUID workspaceId) { access.admin(workspaceId);return service.list(workspaceId); }
    @PostMapping("/sync") public List<UnipileAccountService.AccountView> sync(@PathVariable UUID workspaceId) { access.admin(workspaceId);return service.sync(workspaceId); }
    @PostMapping("/group-access") public UnipileAccountService.GroupView group(@PathVariable UUID workspaceId,@RequestParam UUID groupId,@RequestParam String accountId) { access.admin(workspaceId);return service.checkGroup(workspaceId,groupId,accountId); }
    @GetMapping("/tasks") public List<UnipileAccountService.TaskView> tasks(@PathVariable UUID workspaceId,@RequestParam UUID groupId) { access.admin(workspaceId);return service.tasks(workspaceId,groupId); }
    @PostMapping("/bind") public void bind(@PathVariable UUID workspaceId,@RequestBody BindRequest r) { access.admin(workspaceId);service.bind(workspaceId,r.groupId(),r.taskId(),r.accountId(),r.sha256()); }
    @PostMapping("/{accountId}/pause") public void pause(@PathVariable UUID workspaceId,@PathVariable String accountId,@RequestBody PauseRequest r) { access.admin(workspaceId);service.setPaused(workspaceId,accountId,r.paused()); }
}
