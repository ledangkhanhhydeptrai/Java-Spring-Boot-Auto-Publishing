package com.socialhub.media.drive;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

/** All endpoints require the existing JWT cookie, workspace owner role and POST CSRF protection. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/drive-media/oauth")
public class DriveOAuthController {
    private final DriveOAuthService service;
    public DriveOAuthController(DriveOAuthService service){this.service=service;}
    @GetMapping public DriveOAuthService.Status status(@PathVariable UUID workspaceId){return service.status(workspaceId);}
    @PostMapping("/start") public DriveOAuthService.Start start(@PathVariable UUID workspaceId){return service.start(workspaceId);}
    @PostMapping("/finish") public DriveOAuthService.Status finish(@PathVariable UUID workspaceId,@RequestBody DriveOAuthService.Finish request){return service.finish(workspaceId,request);}
    @PostMapping("/disconnect") public DriveOAuthService.Status disconnect(@PathVariable UUID workspaceId){return service.disconnect(workspaceId);}
}
