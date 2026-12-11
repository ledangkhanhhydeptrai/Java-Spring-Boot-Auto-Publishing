package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company")
public class CompanySheetAuditController {
    private final AccessService access;
    private final CompanySheetAuditService service;
    public CompanySheetAuditController(AccessService access, CompanySheetAuditService service) {
        this.access = access;
        this.service = service;
    }
    @PostMapping("/audit")
    public CompanySheetAuditService.Page audit(@PathVariable UUID workspaceId,
            @RequestBody CompanySheetAuditService.Request request) {
        access.admin(workspaceId);
        return service.audit(workspaceId, request);
    }
}
