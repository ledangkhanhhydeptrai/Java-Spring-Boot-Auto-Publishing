package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/** Administrative shared Brand setting, never starts, moves or rewrites existing jobs. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/brand-interval")
public class CompanySheetBrandIntervalController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccessService access;
    public CompanySheetBrandIntervalController(JdbcTemplate db,TransactionTemplate tx,AccessService access){
        this.db=db;this.tx=tx;this.access=access;
    }
    public record Current(String brand,Integer minutes,OffsetDateTime updatedAt,int sourceCount){}
    public record Request(Integer minutes,OffsetDateTime expectedUpdatedAt,boolean reset){}
    private static ApiException bad(String m){return new ApiException(HttpStatus.BAD_REQUEST,m);}
    private static ApiException conflict(String m){return new ApiException(HttpStatus.CONFLICT,m);}
    private String brand(UUID w,UUID id,boolean lock){
        var names=db.query("SELECT brand_name FROM company_sheet_sources WHERE id=? AND workspace_id=? AND archived_at IS NULL AND target_platform='THREADS'"
            +(lock?" FOR UPDATE":""),(r,n)->r.getString(1),id,w);
        if(names.size()!=1)throw bad("Không tìm thấy nguồn Threads trong workspace");
        return names.getFirst();
    }
    private Current current(UUID w,String brand){
        int count=Objects.requireNonNull(db.queryForObject("""
            SELECT count(*)::int FROM company_sheet_sources WHERE workspace_id=? AND brand_name=? AND archived_at IS NULL AND target_platform='THREADS'
            """,Integer.class,w,brand));
        return db.query("""
            SELECT gap_minutes,updated_at FROM company_sheet_brand_intervals WHERE workspace_id=? AND brand_name=?
            """,(r,n)->new Current(brand,r.getInt(1),r.getObject(2,OffsetDateTime.class),count),w,brand)
            .stream().findFirst().orElse(new Current(brand,null,null,count));
    }
    @GetMapping
    public Current get(@PathVariable("workspaceId") UUID w,@PathVariable("sourceId") UUID id){
        access.admin(w);
        return current(w,brand(w,id,false));
    }
    @PutMapping
    public Current save(@PathVariable("workspaceId") UUID w,@PathVariable("sourceId") UUID id,@RequestBody Request request){
        access.admin(w);
        if(request==null || (request.reset() ? request.minutes()!=null : request.minutes()==null
            || request.minutes()<1 || request.minutes()>1440))throw bad("Nhập khoảng nghỉ từ 1 đến 1440 phút");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw conflict("Đang bảo trì; chưa thay đổi lịch");
            return Objects.requireNonNull(tx.execute(st->{
                String name=brand(w,id,false);
                CompanySheetPublishCooldown.lockBrand(db,w,name);
                if(!name.equals(brand(w,id,true)))throw conflict("Tên Brand đã thay đổi; tải lại");
                Current old=current(w,name);
                if(!Objects.equals(old.updatedAt(),request.expectedUpdatedAt()))throw conflict("Lịch đã thay đổi; tải lại");
                if(Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM company_sheet_sources s
                    JOIN company_sheet_dispatch_jobs m ON m.source_id=s.id
                    JOIN publishing_jobs j ON j.id=m.job_id
                    WHERE s.workspace_id=? AND s.brand_name=? AND s.target_platform='THREADS'
                      AND j.status='PROCESSING')
                    """,Boolean.class,w,name)))throw conflict("Brand đang đăng bài; chờ hoàn tất trước khi đổi khoảng nghỉ");
                // Do not override sources explicitly using Sheet-provided times.
                if(!request.reset() && Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM company_sheet_sources s WHERE workspace_id=? AND brand_name=? AND archived_at IS NULL
                      AND target_platform='THREADS' AND coalesce(to_jsonb(s)->>'use_sheet_time','false')='true')
                    """,Boolean.class,w,name)))throw conflict("Brand có Sheet đang dùng lịch có sẵn");
                if(request.reset()){
                    db.update("DELETE FROM company_sheet_brand_intervals WHERE workspace_id=? AND brand_name=?",w,name);
                } else {
                    db.update("""
                        INSERT INTO company_sheet_brand_intervals(workspace_id,brand_name,gap_minutes) VALUES(?,?,?)
                        ON CONFLICT(workspace_id,brand_name) DO UPDATE SET gap_minutes=excluded.gap_minutes,updated_at=clock_timestamp()
                        """,w,name,request.minutes());
                }
                db.update("""
                    UPDATE company_sheet_dispatch_status l SET next_check_at=now(),updated_at=now()
                    FROM company_sheet_sources s WHERE l.source_id=s.id AND s.workspace_id=? AND s.brand_name=?
                      AND s.target_platform='THREADS' AND l.live_enabled AND l.state='WAIT_BRAND_COOLDOWN'
                    """,w,name);
                return current(w,name);
            }));
        }
    }
}
