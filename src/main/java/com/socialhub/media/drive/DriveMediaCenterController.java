package com.socialhub.media.drive;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/drive-media")
public class DriveMediaCenterController {
    private final DriveMediaCenterService service;
    public DriveMediaCenterController(DriveMediaCenterService service){this.service=service;}
    @PostMapping("/preview")
    public DriveMediaCenterService.Result preview(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.Request request){return service.direct(workspaceId,request,false);}
    @PostMapping("/inspect")
    public DriveMediaCenterService.Result inspect(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.Request request){return service.inspect(workspaceId,request);}
    @PostMapping("/restore")
    public DriveMediaCenterService.Result restore(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.Request request){return service.restore(workspaceId,request);}
    @PostMapping("/restore-status")
    public DriveMediaCenterService.RestoreStatus restoreStatus(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.Request request){return service.restoreStatus(workspaceId,request);}
    @PostMapping("/convert")
    public DriveMediaCenterService.Result convert(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.Request request){return service.direct(workspaceId,request,true);}
    @PostMapping("/convert-batch")
    public DriveMediaCenterService.BatchResult convertBatch(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.BatchRequest request){return service.convertBatch(workspaceId,request);}
    @PostMapping("/convert-source-batch")
    public DriveMediaCenterService.BatchResult convertSourceBatch(@PathVariable UUID workspaceId,@RequestBody DriveMediaCenterService.SourceBatchRequest request){return service.convertSourceBatch(workspaceId,request);}
    @PostMapping("/sheet/{connectionId}/rows/{row}/preview")
    public DriveMediaCenterService.Result previewRow(@PathVariable UUID workspaceId,@PathVariable UUID connectionId,@PathVariable int row,@RequestBody DriveMediaCenterService.RowRequest request){return service.sheetRow(workspaceId,connectionId,row,request,false);}
    @PostMapping("/sheet/{connectionId}/rows/{row}/convert")
    public DriveMediaCenterService.Result convertRow(@PathVariable UUID workspaceId,@PathVariable UUID connectionId,@PathVariable int row,@RequestBody DriveMediaCenterService.RowRequest request){return service.sheetRow(workspaceId,connectionId,row,request,true);}
}
