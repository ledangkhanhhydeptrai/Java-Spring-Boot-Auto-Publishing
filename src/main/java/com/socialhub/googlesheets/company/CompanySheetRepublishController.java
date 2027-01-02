package com.socialhub.googlesheets.company;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/republish")
public class CompanySheetRepublishController {
    private final CompanySheetRepublishService service;
    public CompanySheetRepublishController(CompanySheetRepublishService service){this.service=service;}
    @PostMapping("/preview")
    public CompanySheetRepublishService.Preview preview(@PathVariable UUID workspaceId,@PathVariable UUID sourceId){
        return service.preview(workspaceId,sourceId);
    }
    @PostMapping("/confirm")
    public CompanySheetRepublishService.Result confirm(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,
            @RequestBody CompanySheetRepublishService.Request request){
        return service.confirm(workspaceId,sourceId,request);
    }
}
