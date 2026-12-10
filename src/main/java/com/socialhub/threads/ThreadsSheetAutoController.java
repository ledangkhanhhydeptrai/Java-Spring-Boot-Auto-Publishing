package com.socialhub.threads;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/social-sheet/threads")
public class ThreadsSheetAutoController {
    private final ThreadsSheetAutoService service;
    public ThreadsSheetAutoController(ThreadsSheetAutoService service){this.service=service;}
    public record Request(String spreadsheetUrl,UUID threadsAccountId,Boolean confirmStart,Boolean allAccounts){}
    @GetMapping("/auto-targets") public List<ThreadsSheetAutoService.Target> targets(@PathVariable UUID workspaceId){return service.accounts(workspaceId);}
    @GetMapping("/auto-sources") public List<ThreadsSheetAutoService.AutoSource> sources(@PathVariable UUID workspaceId){return service.autoSources(workspaceId);}
    @PostMapping("/start") public ThreadsSheetAutoService.Status start(@PathVariable UUID workspaceId,@RequestBody Request r){
        if(r==null||!Boolean.TRUE.equals(r.confirmStart()))throw new ApiException(HttpStatus.BAD_REQUEST,"confirmStart=true bắt buộc");return service.start(workspaceId,r.spreadsheetUrl(),r.threadsAccountId(),Boolean.TRUE.equals(r.allAccounts()));}
    @PostMapping("/preflight") public ThreadsSheetAutoService.Readiness preflight(@PathVariable UUID workspaceId,@RequestBody Request r){
        return service.preflight(workspaceId,r==null?null:r.spreadsheetUrl());}
    @PostMapping("/auto-status") public ThreadsSheetAutoService.Status status(@PathVariable UUID workspaceId,@RequestBody Request r){return service.status(workspaceId,r==null?null:r.spreadsheetUrl());}
    @PostMapping("/auto-pause") public ThreadsSheetAutoService.Status pause(@PathVariable UUID workspaceId,@RequestBody Request r){return service.pause(workspaceId,r==null?null:r.spreadsheetUrl());}
}
