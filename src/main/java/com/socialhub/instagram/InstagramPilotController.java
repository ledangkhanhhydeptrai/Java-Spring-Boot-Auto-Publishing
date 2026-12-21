package com.socialhub.instagram;

import com.socialhub.response.ApiResponse;
import com.socialhub.security.AccessService;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/instagram")
public final class InstagramPilotController {
    private final AccessService access;
    private final InstagramPilotService service;
    InstagramPilotController(AccessService access, InstagramPilotService service) {
        this.access=access;
        this.service=service;
    }
    public record PrepareRequest(UUID accountId, UUID postId) {}

    @GetMapping
    public ApiResponse<InstagramPilotService.Snapshot> snapshot(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.snapshot(workspaceId));
    }
    @PostMapping("/prepare")
    public ApiResponse<InstagramPilotService.Job> prepare(@PathVariable UUID workspaceId,@RequestBody PrepareRequest request) {
        access.admin(workspaceId);
        if (request.accountId()==null || request.postId()==null)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"Account and post required");
        return ApiResponse.success("OK",service.prepare(workspaceId,request.accountId(),request.postId()));
    }
    @PostMapping("/jobs/{jobId}/check")
    public ApiResponse<InstagramPilotService.Job> check(@PathVariable UUID workspaceId,@PathVariable UUID jobId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.check(workspaceId,jobId));
    }
    @PostMapping("/jobs/{jobId}/publish")
    public ApiResponse<InstagramPilotService.Job> publish(@PathVariable UUID workspaceId,@PathVariable UUID jobId) {
        access.admin(workspaceId);
        return ApiResponse.success("OK",service.publish(workspaceId,jobId));
    }
    @PostMapping("/accounts/{accountId}/disconnect")
    public ApiResponse<Void> disconnect(@PathVariable UUID workspaceId,@PathVariable UUID accountId) {
        access.admin(workspaceId);
        service.disconnect(workspaceId,accountId);
        return ApiResponse.success("OK",null);
    }
}
