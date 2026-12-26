package com.socialhub.googlesheets.company;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}")
public class CompanySheetCancelledRetryController {
    private final CompanySheetCancelledRetryService service;
    public CompanySheetCancelledRetryController(CompanySheetCancelledRetryService service) { this.service=service; }
    public record Request(Boolean confirmRetry) {}
    @PostMapping("/rows/{row}/cancelled-retry")
    public CompanySheetCancelledRetryService.Result retry(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,
            @PathVariable int row,@RequestBody Request request) {
        return service.retry(workspaceId,sourceId,row,request!=null&&Boolean.TRUE.equals(request.confirmRetry()));
    }
}
