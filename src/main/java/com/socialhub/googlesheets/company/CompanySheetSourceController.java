package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources")
public class CompanySheetSourceController {
    private final AccessService access;
    private final CompanySheetSourceService service;
    public CompanySheetSourceController(AccessService access, CompanySheetSourceService service) { this.access = access; this.service = service; }

    @GetMapping
    public List<CompanySheetSourceService.Source> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "brand", required = false) String brand) {
        access.admin(workspaceId); return service.list(workspaceId, brand);
    }
    @GetMapping("/{sourceId}")
    public CompanySheetSourceService.Source get(@PathVariable UUID workspaceId, @PathVariable UUID sourceId) {
        access.admin(workspaceId); return service.get(workspaceId, sourceId);
    }
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CompanySheetSourceService.Source create(@PathVariable UUID workspaceId, @RequestBody CompanySheetSourceService.CreateRequest request) {
        access.admin(workspaceId); return service.create(workspaceId, request);
    }
    @PostMapping("/automatic")
    @ResponseStatus(HttpStatus.CREATED)
    public CompanySheetSourceService.Source createAutomatic(@PathVariable UUID workspaceId,
            @RequestBody CompanySheetSourceService.AutomaticCreateRequest request) {
        access.admin(workspaceId); return service.createAutomatic(workspaceId, request);
    }
    @PutMapping("/{sourceId}")
    public CompanySheetSourceService.Source metadata(@PathVariable UUID workspaceId, @PathVariable UUID sourceId,
                                                     @RequestBody CompanySheetSourceService.MetadataRequest request) {
        access.admin(workspaceId); return service.updateMetadata(workspaceId, sourceId, request);
    }
    @PutMapping("/{sourceId}/desired-enabled")
    public CompanySheetSourceService.Source enable(@PathVariable UUID workspaceId, @PathVariable UUID sourceId,
                                                   @RequestBody CompanySheetSourceService.EnabledRequest request) {
        access.admin(workspaceId); return service.setEnabled(workspaceId, sourceId, request);
    }
    @PutMapping("/desired-enabled")
    public CompanySheetSourceService.BatchResult enableAll(@PathVariable UUID workspaceId,
                                                          @RequestBody CompanySheetSourceService.EnabledRequest request) {
        access.admin(workspaceId); return service.setAllEnabled(workspaceId, request);
    }
    @GetMapping("/{sourceId}/audit")
    public CompanySheetAuditService.Page audit(@PathVariable UUID workspaceId, @PathVariable UUID sourceId,
                                              @RequestParam(required = false) Integer startRow) {
        access.admin(workspaceId); return service.auditSource(workspaceId, sourceId, startRow);
    }
}
