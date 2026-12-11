package com.socialhub.googlesheets.company;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/schedule")
public class CompanySheetScheduleController {
    private final CompanySheetScheduleService service;
    public CompanySheetScheduleController(CompanySheetScheduleService service){this.service=service;}
    @GetMapping("/preview")
    public CompanySheetScheduleService.Preview preview(@PathVariable UUID workspaceId){return service.preview(workspaceId);}
}
