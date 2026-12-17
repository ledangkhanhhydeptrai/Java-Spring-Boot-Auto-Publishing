package com.socialhub.googlesheets.company;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company")
public class CompanySheetDispatchController {
    private final CompanySheetDispatchService service;
    public CompanySheetDispatchController(CompanySheetDispatchService service){this.service=service;}
    public record MultiBrandRequest(Boolean confirm,Boolean confirmWorkspacePool){}
    @PostMapping("/multi-brand/enable")
    public CompanySheetDispatchService.Report multiBrand(@PathVariable UUID workspaceId,@RequestBody MultiBrandRequest request){
        return service.enableMultiBrand(workspaceId,request==null?null:request.confirm(),request==null?null:request.confirmWorkspacePool());
    }
    @GetMapping("/dispatch")
    public CompanySheetDispatchService.Report report(@PathVariable UUID workspaceId,
        @RequestParam(name="brand",required=false) String brand){return service.report(workspaceId,brand);}
    @PutMapping("/dispatch")
    public CompanySheetDispatchService.Report all(@PathVariable UUID workspaceId,@RequestBody CompanySheetDispatchService.Request request){return service.configure(workspaceId,null,request);}
    @PutMapping("/sources/{sourceId}/dispatch")
    public CompanySheetDispatchService.Report one(@PathVariable UUID workspaceId,@PathVariable UUID sourceId,@RequestBody CompanySheetDispatchService.Request request){return service.configure(workspaceId,sourceId,request);}
}
