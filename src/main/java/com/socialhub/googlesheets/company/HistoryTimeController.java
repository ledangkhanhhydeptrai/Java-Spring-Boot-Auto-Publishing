package com.socialhub.googlesheets.company;

import com.socialhub.security.AccessService;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.googlesheets.company.CompanySheetWritebackGrid.Grid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.time.*;
import java.net.URI;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/history-time")
public class HistoryTimeController {
    private final AccessService access;
    private final CompanySheetTimeBackfill backfill;
    private final CompanySheetWritebackGoogle google;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final boolean enabled;
    public HistoryTimeController(AccessService access,CompanySheetTimeBackfill backfill,CompanySheetWritebackGoogle google,
            JdbcTemplate db,TransactionTemplate tx,@Value("${app.company-sheet.writeback.enabled:false}") boolean enabled){
        this.access=access;this.backfill=backfill;this.google=google;this.db=db;this.tx=tx;this.enabled=enabled;
    }
    public record Request(int row,UUID ticket,boolean confirm){}
    public record Result(int row,String state,String time,UUID ticket){}
    private record Scope(UUID actor,UUID workspace,UUID source,int row){}
    private record Tab(String spreadsheet,int gid){}
    private record Check(Scope scope,Tab tab,Grid before,String time,Instant expires){}
    private final Map<UUID,Check> tickets=new LinkedHashMap<>();
    private synchronized UUID remember(Check check){
        tickets.values().removeIf(v->!v.expires().isAfter(Instant.now()));
        if(tickets.size()>=512)tickets.remove(tickets.keySet().iterator().next());
        UUID id=UUID.randomUUID();tickets.put(id,check);return id;
    }
    private synchronized Check consume(UUID ticket,Scope scope){
        Check check=tickets.get(ticket);
        if(check==null || !check.scope().equals(scope))return null;
        tickets.remove(ticket);
        return check.expires().isAfter(Instant.now())?check:null;
    }
    private Optional<Tab> target(Scope scope,boolean lock){
        // Compatible with both V84 and SheetClock. Never touch planned times.
        var tabs=db.query("""
            SELECT s.spreadsheet_id,s.tab_gid FROM company_sheet_sources s
            WHERE s.id=? AND s.workspace_id=? AND s.archived_at IS NULL AND s.target_platform='THREADS'
              AND coalesce(to_jsonb(s)->>'use_sheet_time','false')='false'
              AND NOT EXISTS(SELECT 1 FROM company_sheet_draft_rows d WHERE d.source_id=s.id AND d.source_row_number=?)
              AND NOT EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m WHERE m.source_id=s.id AND m.source_row_number=?)
            """+(lock?" FOR UPDATE OF s NOWAIT":""),(r,n)->new Tab(r.getString(1),r.getInt(2)),
            scope.source(),scope.workspace(),scope.row(),scope.row());
        return tabs.stream().findFirst();
    }
    static String validate(Grid grid){
        CompanySheetRows.validateHeader(grid.header());
        if(!grid.emptyTimeCell() || !grid.row().get(12).isEmpty() || grid.timeMode()!=CompanySheetWritebackGrid.TimeMode.LITERAL
            || grid.unsafePublishResultFormula() || grid.formulas().contains(12))return "PROTECTED";
        if(CompanySheetApprovalRules.status(grid.row().get(6))!=CompanySheetApprovalRules.Status.COMPLETED)return "NOT_COMPLETED";
        if(!CompanySheetCompletedDraftRules.threadsPermalink(grid.row().get(11).strip()))return "INVALID_LINK";
        if(grid.row().get(2).isBlank() || grid.formulas().contains(2) || grid.formulas().contains(3))return "CONTENT";
        return "OK";
    }
    private static Result status(int row,String state){return new Result(row,state,null,null);}
    @PostMapping
    public Result run(@PathVariable("workspaceId") UUID w,@PathVariable("sourceId") UUID id,@RequestBody Request req){
        access.admin(w);
        int row=req.row();
        if(!enabled || row<2 || row>10000000)return status(row,"DISABLED");
        Scope scope=new Scope(access.userId(),w,id,row);
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)return status(row,"BUSY");
            if(req.confirm()){
                Check checked=consume(req.ticket(),scope);
                if(checked==null)return status(row,"EXPIRED");
                String token=google.token(w);
                Grid fresh=google.read(checked.tab().spreadsheet(),checked.tab().gid(),row,token);
                if(!fresh.equals(checked.before()) || !"OK".equals(validate(fresh)))return status(row,"CHANGED");
                return tx.execute(st->{
                    access.admin(w);
                    if(!target(scope,true).filter(checked.tab()::equals).isPresent())return status(row,"SCOPE");
                    try{
                        google.write(w,checked.tab().spreadsheet(),checked.tab().gid(),row,Map.of("M"+row,checked.time()),fresh,token);
                        Grid after=google.read(checked.tab().spreadsheet(),checked.tab().gid(),row,token);
                        var expected=new ArrayList<>(fresh.row());expected.set(12,checked.time());
                        if(expected.equals(after.row()) && fresh.layout().equals(after.layout()) && fresh.header().equals(after.header()) && after.formulas().equals(fresh.formulas()))
                            return new Result(row,"WRITTEN",checked.time(),null);
                    }catch(InterruptedException ex){Thread.currentThread().interrupt();}
                    catch(Exception ex){return status(row,"VERIFY");}
                    return status(row,"VERIFY");
                });
            }
            var target=target(scope,false);
            if(target.isEmpty())return status(row,"SCOPE");
            var tab=target.get();
            Grid grid=google.read(tab.spreadsheet(),tab.gid(),row,google.token(w));
            String reason=validate(grid);
            if(!"OK".equals(reason))return status(row,reason);
            String path=URI.create(grid.row().get(11).strip()).getRawPath();
            String main=grid.row().get(2).strip(),cta=grid.row().get(3).strip();
            var found=backfill.history(w,path,cta.isEmpty()?main:main+"\n\n"+cta);
            if(found.time()==null)return status(row,found.state());
            UUID ticket=remember(new Check(scope,tab,grid,found.time(),Instant.now().plusSeconds(600)));
            return new Result(row,"READY",found.time(),ticket);
        }catch(InterruptedException ex){Thread.currentThread().interrupt();return status(row,"BUSY");}
        catch(Exception e){return status(row,req.confirm()?"VERIFY":"READ_FAILED");}
    }
}
