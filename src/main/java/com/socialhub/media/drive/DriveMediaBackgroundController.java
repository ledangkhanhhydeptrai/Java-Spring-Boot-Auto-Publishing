package com.socialhub.media.drive;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.socialhub.response.ApiResponse;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@ConditionalOnProperty(prefix="app.runtime",name="role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/workspaces/{workspaceId}/drive-media/background")
public class DriveMediaBackgroundController {
    private final DriveMediaBackgroundService service;
    public DriveMediaBackgroundController(DriveMediaBackgroundService service){this.service=service;}
    @PostMapping public DriveMediaBackgroundService.Run start(@PathVariable UUID workspaceId,@RequestBody DriveMediaBackgroundService.Start request){return service.start(workspaceId,request);}
    @GetMapping("/latest") public ApiResponse<DriveMediaBackgroundService.Run> latest(@PathVariable UUID workspaceId){return ApiResponse.success("Success",service.latest(workspaceId));}
    @GetMapping("/{runId}") public DriveMediaBackgroundService.Run status(@PathVariable UUID workspaceId,@PathVariable UUID runId,@RequestParam(defaultValue="false") boolean detail){return service.status(workspaceId,runId,detail);}
}
