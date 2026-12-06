package com.socialhub.media.drive;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-identity")
public class WorkspaceGoogleIdentityController {
    private final WorkspaceGoogleIdentityService service;
    public WorkspaceGoogleIdentityController(WorkspaceGoogleIdentityService service){this.service=service;}
    @GetMapping public WorkspaceGoogleIdentityService.Status status(@PathVariable UUID workspaceId){return service.status(workspaceId);}
    @PostMapping("/provision") public WorkspaceGoogleIdentityService.Status provision(@PathVariable UUID workspaceId){return service.provision(workspaceId);}
    @PostMapping("/check") public WorkspaceGoogleIdentityService.Permission check(@PathVariable UUID workspaceId,@RequestBody WorkspaceGoogleIdentityService.Check request){return service.check(workspaceId,request);}
}
