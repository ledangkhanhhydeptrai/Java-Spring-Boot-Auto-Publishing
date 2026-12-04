package com.socialhub.googlesheets.controller;

import com.socialhub.googlesheets.service.ThreadsPrivateResultSheetService;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/connections/{connectionId}/private-results")
public class ThreadsPrivateResultSheetController {
    private final ThreadsPrivateResultSheetService service;
    public ThreadsPrivateResultSheetController(ThreadsPrivateResultSheetService service){this.service=service;}
    @GetMapping public ThreadsPrivateResultSheetService.Status status(@PathVariable UUID workspaceId,@PathVariable UUID connectionId){return service.status(workspaceId,connectionId);}
    @PostMapping("/start") public ThreadsPrivateResultSheetService.Start start(@PathVariable UUID workspaceId,@PathVariable UUID connectionId){return service.start(workspaceId,connectionId);}
    @PostMapping("/finish") public ThreadsPrivateResultSheetService.Status finish(@PathVariable UUID workspaceId,@PathVariable UUID connectionId,@RequestBody ThreadsPrivateResultSheetService.Finish request){return service.finish(workspaceId,connectionId,request);}
    @PostMapping("/create") public ThreadsPrivateResultSheetService.Status create(@PathVariable UUID workspaceId,@PathVariable UUID connectionId){return service.create(workspaceId,connectionId);}
    @PostMapping("/sync") public ThreadsPrivateResultSheetService.Status sync(@PathVariable UUID workspaceId,@PathVariable UUID connectionId){return service.syncNow(workspaceId,connectionId);}
    @PostMapping("/disconnect") public ThreadsPrivateResultSheetService.Status disconnect(@PathVariable UUID workspaceId,@PathVariable UUID connectionId){return service.disconnect(workspaceId,connectionId);}
}
