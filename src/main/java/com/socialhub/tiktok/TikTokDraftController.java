package com.socialhub.tiktok;

import com.socialhub.response.ApiResponse;
import com.socialhub.security.AccessService;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/tiktok")
public final class TikTokDraftController {
    private final AccessService access;
    private final TikTokDraftService service;
    TikTokDraftController(AccessService access,TikTokDraftService service) { this.access=access; this.service=service; }

    @GetMapping
    public ApiResponse<TikTokDraftService.Snapshot> snapshot(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.snapshot(workspaceId));
    }
    @PostMapping(value="/drafts",consumes="multipart/form-data")
    public ApiResponse<TikTokDraftService.Job> upload(@PathVariable UUID workspaceId,
        @RequestParam UUID accountId,@RequestParam boolean consent,@RequestParam("file") MultipartFile file) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.upload(workspaceId,accountId,file,consent));
    }
    @PostMapping("/jobs/{jobId}/check")
    public ApiResponse<TikTokDraftService.Job> check(@PathVariable UUID workspaceId,@PathVariable UUID jobId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.check(workspaceId,jobId));
    }
    @PostMapping("/accounts/{accountId}/disconnect")
    public ApiResponse<TikTokDraftService.Account> disconnect(@PathVariable UUID workspaceId,@PathVariable UUID accountId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.disconnect(workspaceId,accountId));
    }
}
