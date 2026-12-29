package com.socialhub.threads;

import com.socialhub.security.AccessService;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

/** Workspace-admin only. GETs never call Meta; POST refresh is explicitly opt-in. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/threads-analytics")
public class ThreadsAnalyticsController {
    private final AccessService access;
    private final ThreadsAnalyticsService service;

    public ThreadsAnalyticsController(AccessService access, ThreadsAnalyticsService service) {
        this.access=access; this.service=service;
    }

    @GetMapping("/sources")
    public ThreadsAnalyticsService.Sources sources(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return service.sources(workspaceId);
    }

    @GetMapping("/sources/{sourceId}")
    public ThreadsAnalyticsService.Ranking ranking(@PathVariable UUID workspaceId, @PathVariable UUID sourceId,
            @RequestParam(defaultValue="ENGAGEMENT") ThreadsAnalyticsMetrics.Sort metric,
            @RequestParam(defaultValue="0") int offset, @RequestParam(defaultValue="50") int limit) {
        access.admin(workspaceId);
        return service.ranking(workspaceId,sourceId,metric,offset,limit);
    }

    @PostMapping("/sources/{sourceId}/refresh")
    public ThreadsAnalyticsService.RefreshResult refresh(@PathVariable UUID workspaceId, @PathVariable UUID sourceId) {
        access.admin(workspaceId);
        return service.refresh(workspaceId,sourceId);
    }
}
