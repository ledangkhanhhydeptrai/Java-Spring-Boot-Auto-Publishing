package com.socialhub.googlesheets.company;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/account-mapping")
public class CompanySheetAccountMappingController {
    private final CompanySheetAccountMapping mapping;
    public CompanySheetAccountMappingController(CompanySheetAccountMapping mapping){this.mapping=mapping;}
    @GetMapping
    public CompanySheetAccountMapping.Report preview(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,
            @RequestParam(required=false) Integer startRow){return mapping.preview(workspaceId,sourceId,startRow);}
}
