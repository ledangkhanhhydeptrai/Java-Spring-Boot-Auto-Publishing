package com.socialhub.googlesheets.company;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company")
public class CompanySheetProgressController {
    private final CompanySheetProgressService progress;
    private final CompanySheetReceiptService receipts;
    public CompanySheetProgressController(CompanySheetProgressService progress,CompanySheetReceiptService receipts){
        this.progress=progress;this.receipts=receipts;
    }
    @GetMapping("/progress")
    public CompanySheetProgressService.Report progress(@PathVariable UUID workspaceId,
            @RequestParam(name="brand",required=false) String brand){
        return progress.report(workspaceId,brand);
    }
    @GetMapping("/sources/{sourceId}/rows/{row}/receipt-preview")
    public CompanySheetReceiptService.Preview receipt(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,@PathVariable int row){
        return receipts.preview(workspaceId,sourceId,row);
    }
}
