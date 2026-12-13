package com.socialhub.googlesheets.company;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/discovery")
public class CompanySheetDiscoveryController {
    private final CompanySheetDiscoveryService service;
    public CompanySheetDiscoveryController(CompanySheetDiscoveryService service){this.service=service;}
    @GetMapping
    public CompanySheetDiscoveryService.Status status(@PathVariable UUID workspaceId,@PathVariable UUID sourceId){
        return service.status(workspaceId,sourceId);
    }
    @PutMapping
    public CompanySheetDiscoveryService.Status configure(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,
            @RequestBody CompanySheetDiscoveryService.Request request){
        return service.configure(workspaceId,sourceId,request);
    }
    @PostMapping("/rescan")
    public CompanySheetDiscoveryService.Status rescan(@PathVariable UUID workspaceId,@PathVariable UUID sourceId){
        return service.rescan(workspaceId,sourceId);
    }
}
