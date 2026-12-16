package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/publish-goal")
public class CompanySheetGoalController {
    private final AccessService access;
    private final CompanySheetSourceService sources;
    private final CompanySheetDraftService drafts;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    public CompanySheetGoalController(AccessService access,CompanySheetSourceService sources,
            CompanySheetDraftService drafts,JdbcTemplate db,TransactionTemplate tx){
        this.access=access;this.sources=sources;this.drafts=drafts;this.db=db;this.tx=tx;
    }
    public record Current(String mode,Integer target,int gapSeconds,Integer remainingAtScan,
                          OffsetDateTime scannedAt,OffsetDateTime updatedAt){}
    public record Request(String mode,Integer target){}
    public record Preview(String mode,int target,CompanySheetGoalRules.Estimate estimate,int inspected,
                          int excluded,int completed,int pages,OffsetDateTime scannedAt,UUID ticket){}
    public record Save(UUID ticket,boolean reset){}
    private record Scope(UUID workspace,UUID source,UUID actor){}
    private record Checked(Scope scope,Preview preview,OffsetDateTime priorRevision,Instant expires){}
    private final Map<UUID,Checked> previews=new LinkedHashMap<>();
    private synchronized UUID remember(Checked value){
        previews.values().removeIf(v->!v.expires().isAfter(Instant.now()));
        if(previews.size()>=256)previews.remove(previews.keySet().iterator().next());
        UUID ticket=UUID.randomUUID();previews.put(ticket,value);return ticket;
    }
    private synchronized Checked consume(UUID ticket,Scope scope){
        Checked value=previews.get(ticket);
        if(value==null || !value.scope().equals(scope))return null;
        previews.remove(ticket);
        return value.expires().isAfter(Instant.now())?value:null;
    }
    private static ApiException bad(String m){return new ApiException(HttpStatus.BAD_REQUEST,m);}
    private static ApiException conflict(String m){return new ApiException(HttpStatus.CONFLICT,m);}
    private Scope scope(UUID w,UUID id){
        access.admin(w);
        if(!"THREADS".equals(sources.get(w,id).targetPlatform()))throw bad("Chỉ áp dụng cho Threads");
        if(Boolean.TRUE.equals(db.queryForObject("""
            SELECT coalesce(to_jsonb(s)->>'use_sheet_time','false')='true'
            FROM company_sheet_sources s WHERE s.id=? AND s.workspace_id=?
            """,Boolean.class,id,w)))throw conflict("Brand đang dùng lịch có sẵn trong Sheet");
        return new Scope(w,id,access.userId());
    }
    private Current current(UUID id){
        return db.query("""
            SELECT mode,target,gap_seconds,remaining_at_scan,scanned_at,updated_at
            FROM company_sheet_brand_publish_goals WHERE source_id=?
            """,(r,n)->new Current(r.getString(1),r.getInt(2),r.getInt(3),r.getInt(4),
            r.getObject(5,OffsetDateTime.class),r.getObject(6,OffsetDateTime.class)),id)
            .stream().findFirst().orElse(new Current("DEFAULT",null,600,null,null,null));
    }
    @GetMapping
    public Current get(@PathVariable("workspaceId") UUID w,@PathVariable("sourceId") UUID id){
        scope(w,id);return current(id);
    }
    @PostMapping("/preview")
    public Preview preview(@PathVariable("workspaceId") UUID w,@PathVariable("sourceId") UUID id,@RequestBody Request req){
        Scope scope=scope(w,id);
        if(req==null || req.target()==null)throw bad("Nhập mục tiêu");
        // Validate before expensive Sheet reads.
        try{CompanySheetGoalRules.calculate(req.mode(),req.target(),1);}
        catch(IllegalArgumentException e){throw bad(e.getMessage());}
        Current before=current(id);
        var count=drafts.goalCount(w,id);
        if(!scope.equals(scope(w,id)))throw conflict("Quyền nguồn đã thay đổi");
        var estimate=CompanySheetGoalRules.calculate(req.mode(),req.target(),count.eligible());
        OffsetDateTime scanned=OffsetDateTime.now();
        var info=new Preview(req.mode(),req.target(),estimate,count.inspected(),count.excluded(),count.completed(),count.pages(),scanned,null);
        if(!estimate.feasible())return info;
        UUID ticket=remember(new Checked(scope,info,before.updatedAt(),Instant.now().plusSeconds(300)));
        return new Preview(info.mode(),info.target(),info.estimate(),info.inspected(),info.excluded(),info.completed(),info.pages(),scanned,ticket);
    }
    @PutMapping
    public Current save(@PathVariable("workspaceId") UUID w,@PathVariable("sourceId") UUID id,@RequestBody Save req){
        Scope scope=scope(w,id);
        if(req==null || (req.reset() && req.ticket()!=null) || (!req.reset() && req.ticket()==null))throw bad("Thiếu xác nhận lịch");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw conflict("Đang bảo trì; chưa thay đổi lịch");
            Checked checked=req.reset()?null:consume(req.ticket(),scope);
            if(!req.reset() && checked==null)throw conflict("Kết quả tính đã hết hạn; vui lòng tính lại");
            return Objects.requireNonNull(tx.execute(st->{
                var locked=db.query("SELECT id FROM company_sheet_sources WHERE id=? AND workspace_id=? FOR UPDATE",
                        (r,n)->r.getObject(1,UUID.class),id,w);
                if(locked.size()!=1 || !scope.equals(scope(w,id)))throw conflict("Nguồn đã thay đổi");
                if(checked==null){
                    db.update("DELETE FROM company_sheet_brand_publish_goals WHERE source_id=?",id);
                }else{
                    if(!Objects.equals(current(id).updatedAt(),checked.priorRevision()))throw conflict("Lịch đã được thay đổi; tính lại");
                    var p=checked.preview();
                    db.update("""
                        INSERT INTO company_sheet_brand_publish_goals
                            (source_id,mode,target,remaining_at_scan,gap_seconds,scanned_at)
                        VALUES(?,?,?,?,?,?) ON CONFLICT(source_id) DO UPDATE SET
                            mode=excluded.mode,target=excluded.target,remaining_at_scan=excluded.remaining_at_scan,
                            gap_seconds=excluded.gap_seconds,scanned_at=excluded.scanned_at,updated_at=clock_timestamp()
                        """,id,p.mode(),p.target(),p.estimate().remaining(),p.estimate().gapSeconds(),p.scannedAt());
                }
                // Wake only the sleeping cooldown state. Do not override errors, pause or writeback.
                db.update("""
                    UPDATE company_sheet_dispatch_status SET next_check_at=now(),updated_at=now()
                    WHERE source_id=? AND live_enabled=true AND state='WAIT_BRAND_COOLDOWN'
                    """,id);
                return current(id);
            }));
        }
    }
}
