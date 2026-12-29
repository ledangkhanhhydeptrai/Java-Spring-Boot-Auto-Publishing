package com.socialhub.tiktok;

import com.socialhub.response.ApiResponse;
import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import org.springframework.http.HttpStatus;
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
    @PostMapping("/accounts/{accountId}/creator-info")
    public ApiResponse<TikTokApi.CreatorInfo> creatorInfo(@PathVariable UUID workspaceId,@PathVariable UUID accountId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.creatorInfo(workspaceId,accountId));
    }
    @PostMapping(value="/media-preflight",consumes="multipart/form-data")
    public ApiResponse<TikTokMediaValidator.Metadata> preflight(@PathVariable UUID workspaceId,
        @RequestParam("file") MultipartFile file) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.preflight(file));
    }
    @PostMapping(value="/direct-posts",consumes="multipart/form-data")
    public ApiResponse<TikTokDraftService.Job> directPost(@PathVariable UUID workspaceId,
        @RequestParam UUID accountId,@RequestParam boolean consent,@RequestParam String expectedNickname,
        @RequestParam String title,@RequestParam String privacyLevel,
        @RequestParam boolean disableComment,@RequestParam boolean disableDuet,@RequestParam boolean disableStitch,
        @RequestParam boolean brandContent,@RequestParam boolean brandOrganic,@RequestParam boolean aiGenerated,
        @RequestParam("file") MultipartFile file) {
        access.admin(workspaceId);
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đang bảo trì");
            return ApiResponse.success("OK",service.directPost(workspaceId,accountId,file,consent,
                new TikTokApi.DirectPostOptions(title,privacyLevel,disableComment,disableDuet,disableStitch,
                    brandContent,brandOrganic,aiGenerated),expectedNickname));
        }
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
