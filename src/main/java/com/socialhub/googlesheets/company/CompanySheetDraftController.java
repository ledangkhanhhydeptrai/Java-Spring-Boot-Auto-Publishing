package com.socialhub.googlesheets.company;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/drafts")
public class CompanySheetDraftController {
    private final CompanySheetDraftService service;
    public CompanySheetDraftController(CompanySheetDraftService service){this.service=service;}
    @PostMapping("/preview")
    public CompanySheetDraftService.Preview preview(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,@RequestBody CompanySheetDraftService.Request request){
        return service.preview(workspaceId,sourceId,request);
    }
    @PostMapping("/confirm")
    public CompanySheetDraftService.Result confirm(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,@RequestBody CompanySheetDraftService.Request request){
        return service.confirm(workspaceId,sourceId,request);
    }
}
