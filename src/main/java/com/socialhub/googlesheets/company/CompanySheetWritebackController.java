package com.socialhub.googlesheets.company;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}")
public class CompanySheetWritebackController {
    private final CompanySheetWritebackService service;
    public CompanySheetWritebackController(CompanySheetWritebackService service){this.service=service;}
    public record Request(Boolean confirmWrite){}
    @PostMapping("/rows/{row}/writeback")
    public CompanySheetWritebackService.Result write(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,
            @PathVariable int row,@RequestBody Request request){
        return service.write(workspaceId,sourceId,row,request!=null&&Boolean.TRUE.equals(request.confirmWrite()));
    }
    @GetMapping("/writeback")
    public CompanySheetWritebackService.Report status(@PathVariable UUID workspaceId,@PathVariable UUID sourceId){
        return service.report(workspaceId,sourceId);
    }
}
