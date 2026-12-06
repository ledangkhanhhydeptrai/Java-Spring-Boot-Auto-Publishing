package com.socialhub.media.drive;
import org.springframework.web.bind.annotation.*;
import java.util.*;
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/drive-media/roots")
public class DriveRootRegistryController {
    private final DriveRootRegistry registry;
    public DriveRootRegistryController(DriveRootRegistry registry){this.registry=registry;}
    @GetMapping public List<DriveRootRegistry.Root> list(@PathVariable UUID workspaceId){return registry.list(workspaceId);}
    @PostMapping("/batch") public List<DriveRootRegistry.BatchItem> requestBatch(@PathVariable UUID workspaceId,@RequestBody DriveRootRegistry.BatchRequest request){return registry.requestBatch(workspaceId,request);}
    @PostMapping public List<DriveRootRegistry.Root> request(@PathVariable UUID workspaceId,@RequestBody DriveRootRegistry.Request request){return registry.request(workspaceId,request);}
}
