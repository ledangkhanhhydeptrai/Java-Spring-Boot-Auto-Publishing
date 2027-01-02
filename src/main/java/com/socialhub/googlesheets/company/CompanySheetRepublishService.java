package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;

/** Explicit full-tab rollover, not retry/requeue of any previous publishing job.
 * All existing row bindings, post IDs, attempts and receipts stay attached to
 * their retired source. The ordinary discovery/dispatch path owns new work. */
@Service
public class CompanySheetRepublishService {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetSourceService sources;
    private final CompanySheetAuditService audit;
    private final TransactionTemplate tx;
    private final Map<UUID,Ticket> tickets=new LinkedHashMap<>();

    public CompanySheetRepublishService(JdbcTemplate db, AccessService access,
            CompanySheetSourceService sources, CompanySheetAuditService audit, TransactionTemplate tx) {
        this.db=db;this.access=access;this.sources=sources;this.audit=audit;this.tx=tx;
    }
    private record Ticket(UUID workspace, UUID source, UUID actor, CompanySheetSourceService.Source registered,
                          CompanySheetRepublishRules.Scan scan, Instant expires) {}
    public record Preview(UUID sourceId, UUID ticket, int nextCycle, int approvedRows, int blockedResults,
                          int previousRows, String state) {}
    public record Request(UUID ticket, Boolean confirm) {}
    public record Result(UUID previousSourceId, UUID sourceId, int cycle, int expectedRows, String state) {}

    public Preview preview(UUID w,UUID source) {
        access.admin(w);
        try(var maintenance=MaintenanceGate.tryEnter()) {
            if(maintenance==null) throw conflict("Backend đang bảo trì");
            var registered=sources.get(w,source);
            int previous=assertReady(w,registered);
            var scan=read(w,registered);
            UUID ticket=null;
            if(scan.approved()>0 && scan.blockedResults()==0) {
                ticket=remember(new Ticket(w,source,access.userId(),registered,scan,Instant.now().plusSeconds(300)));
            }
            return new Preview(source,ticket,registered.republishCycle()+1,scan.approved(),scan.blockedResults(),previous,
                ticket==null?"NOT_READY":"READY");
        }
    }

    public Result confirm(UUID w, UUID source, Request request) {
        access.admin(w);
        if(request==null || !Boolean.TRUE.equals(request.confirm()) || request.ticket()==null)
            throw conflict("Cần xác nhận chu kỳ đăng mới từ preview");
        var ticket=consume(request.ticket(),w,source,access.userId());
        if(ticket==null) throw conflict("Preview đã hết hạn hoặc đã dùng; đọc lại trạng thái");
        try(var maintenance=MaintenanceGate.tryEnter()) {
            if(maintenance==null) throw conflict("Backend đang bảo trì");
            var registered=sources.get(w,source);
            if(!registered.equals(ticket.registered())) throw conflict("Nguồn hoặc cấu hình đã thay đổi; preview lại");
            assertReady(w,registered);
            var fresh=read(w,registered);
            if(!fresh.equals(ticket.scan()) || fresh.approved()==0 || fresh.blockedResults()!=0)
                throw conflict("Duyệt Đăng hoặc L/M đã thay đổi; preview lại");
            // Never hold a DB lock during Google calls. The ordinary import and dispatch
            // re-read content, media, approval and exact source before creating work.
            return Objects.requireNonNull(tx.execute(st->{
                access.admin(w);
                db.execute("SET LOCAL lock_timeout = '1s'");
                CompanySheetPublishCooldown.lockBrand(db,w,registered.brandName());
                if(db.queryForList("SELECT id FROM workspaces WHERE id=? FOR NO KEY UPDATE NOWAIT",w).size()!=1)
                    throw conflict("Workspace không tồn tại");
                if(!Boolean.TRUE.equals(db.queryForObject(
                    "SELECT pg_try_advisory_xact_lock(hashtextextended(?,0))",Boolean.class,"sheet-draft:"+w)))
                    throw conflict("Đang nhập nội dung; thử lại sau");
                if(db.queryForList("SELECT id FROM company_sheet_sources WHERE workspace_id=? AND id=? AND archived_at IS NULL FOR UPDATE NOWAIT",w,source).size()!=1)
                    throw conflict("Chu kỳ đã thay đổi; tải lại trang");
                if(!sources.get(w,source).equals(registered)) throw conflict("Cấu hình đã thay đổi");
                // Exclude discovery, dispatch, writeback and job/approval claims racing
                // the rollover. NOWAIT avoids leaving a global queue waiting on this tab.
                db.queryForList("SELECT source_id FROM company_sheet_discovery WHERE source_id=? FOR UPDATE NOWAIT",source);
                db.queryForList("SELECT source_id FROM company_sheet_dispatch_status WHERE source_id=? FOR UPDATE NOWAIT",source);
                db.queryForList("SELECT source_row_number FROM company_sheet_draft_rows WHERE source_id=? ORDER BY source_row_number FOR UPDATE NOWAIT",source);
                db.queryForList("SELECT p.id FROM posts p JOIN company_sheet_draft_rows d ON d.post_id=p.id WHERE d.source_id=? ORDER BY p.id FOR UPDATE OF p NOWAIT",source);
                db.queryForList("SELECT j.id FROM publishing_jobs j JOIN company_sheet_draft_rows d ON d.post_id=j.post_id WHERE d.source_id=? ORDER BY j.id FOR UPDATE OF j NOWAIT",source);
                assertReady(w,registered);
                db.update("UPDATE company_sheet_discovery SET auto_enabled=false,last_state='PAUSED',updated_at=now() WHERE source_id=?",source);
                db.update("UPDATE company_sheet_dispatch_status SET live_enabled=false,state='PAUSED',updated_at=now() WHERE source_id=?",source);
                if(db.update("UPDATE company_sheet_sources SET archived_at=now(),updated_at=now() WHERE id=? AND workspace_id=? AND NOT desired_enabled AND archived_at IS NULL",source,w)!=1)
                    throw conflict("Không thể đóng chu kỳ cũ");
                UUID next=UUID.randomUUID();
                if(db.update("""
                    INSERT INTO company_sheet_sources(id,workspace_id,brand_name,spreadsheet_id,tab_gid,tab_name,
                        priority,desired_enabled,created_at,updated_at,target_platform,facebook_group_id,
                        republish_root_id,republish_cycle,republish_expected_rows)
                    SELECT ?,workspace_id,brand_name,spreadsheet_id,tab_gid,tab_name,priority,false,created_at,now(),
                        target_platform,facebook_group_id,coalesce(republish_root_id,id),republish_cycle+1,?
                    FROM company_sheet_sources WHERE id=? AND workspace_id=? AND archived_at IS NOT NULL
                    """,next,fresh.approved(),source,w)!=1) throw conflict("Không thể mở chu kỳ mới");
                db.update("""
                    INSERT INTO company_sheet_assignee_bindings(workspace_id,source_id,assignee_id,assigned_at)
                    SELECT workspace_id,?,assignee_id,assigned_at FROM company_sheet_assignee_bindings
                    WHERE source_id=? AND workspace_id=?
                    """,next,source,w);
                db.update("""
                    INSERT INTO company_sheet_brand_publish_goals(source_id,mode,target,remaining_at_scan,gap_seconds,
                        scanned_at,updated_at,start_time,end_time,daily_limit)
                    SELECT ?,mode,target,?,gap_seconds,scanned_at,now(),start_time,end_time,daily_limit
                    FROM company_sheet_brand_publish_goals WHERE source_id=?
                    """,next,fresh.approved(),source);
                db.update("""
                    INSERT INTO company_sheet_discovery(source_id,actor_user_id,auto_enabled,next_row,last_state)
                    VALUES(?,?,false,2,'PAUSED')
                    """,next,access.userId());
                db.update("""
                    INSERT INTO company_sheet_dispatch_status(source_id,actor_user_id,live_enabled,state)
                    VALUES(?,?,false,'PAUSED')
                    """,next,access.userId());
                return new Result(source,next,registered.republishCycle()+1,fresh.approved(),"PAUSED");
            }));
        } catch(PessimisticLockingFailureException e) {
            throw conflict("Sheet đang có tác vụ xử lý; đợi hoàn tất rồi preview lại");
        }
    }

    private CompanySheetRepublishRules.Scan read(UUID w, CompanySheetSourceService.Source s) {
        var approval=audit.approvalRows(w,s.spreadsheetUrl(),s.gid(),s.tabName());
        if(approval.size()<2 || approval.size()>CompanySheetRepublishRules.MAX_ROW)
            throw conflict("Sheet không có dữ liệu Đăng hoặc vượt 10.000 dòng");
        var result=audit.orderPrefix(w,s.spreadsheetUrl(),s.gid(),s.tabName(),approval.size()+1);
        var check=audit.approvalRows(w,s.spreadsheetUrl(),s.gid(),s.tabName());
        try{return CompanySheetRepublishRules.scan(approval,result,check);}
        catch(IllegalArgumentException e){throw conflict(e.getMessage());}
    }

    /** Only settled rows, or untouched jobless drafts, can leave the live cycle.
     * No cancellation, deletion, receipt repair or uncertain-publication replay. */
    private int assertReady(UUID w, CompanySheetSourceService.Source s) {
        if(!"THREADS".equals(s.targetPlatform()) || s.desiredEnabled())
            throw conflict("Tạm dừng đúng Sheet Threads trước khi đăng lại");
        UUID source=s.id();
        if(Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM company_sheet_discovery WHERE source_id=?
                AND (lease_token IS NOT NULL OR lease_until IS NOT NULL))
            OR EXISTS(SELECT 1 FROM company_sheet_dispatch_status WHERE source_id=? AND live_enabled)
            OR EXISTS(SELECT 1 FROM company_sheet_sources WHERE spreadsheet_id=? AND tab_gid=?
                AND id<>? AND archived_at IS NULL)
            """,Boolean.class,source,source,s.spreadsheetId(),Integer.parseInt(s.gid()),source)))
            throw conflict("Sheet còn worker đang chạy hoặc được liên kết với nguồn khác");
        if(Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (
                SELECT 1 FROM company_sheet_draft_rows d
                LEFT JOIN posts p ON p.id=d.post_id AND p.workspace_id=?
                WHERE d.source_id=? AND (
                    p.id IS NULL OR d.hold_reason IS NOT NULL OR EXISTS(SELECT 1 FROM group_publishing_tasks g WHERE g.post_id=p.id)
                    OR NOT (
                        (p.status='DRAFT' AND p.approval_status='NOT_SUBMITTED'
                            AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id)
                            AND NOT EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m WHERE m.source_id=d.source_id AND m.source_row_number=d.source_row_number)
                            AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback wb WHERE wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number))
                        OR (
                            (SELECT count(*) FROM publishing_jobs j WHERE j.post_id=p.id)=1
                            AND EXISTS(
                                SELECT 1 FROM publishing_jobs j
                                JOIN company_sheet_dispatch_jobs m ON m.job_id=j.id AND m.source_id=d.source_id AND m.source_row_number=d.source_row_number
                                JOIN company_sheet_receipt_writeback wb ON wb.source_id=m.source_id AND wb.source_row_number=m.source_row_number AND wb.job_id=j.id
                                WHERE j.post_id=p.id AND j.status='PUBLISHED' AND j.locked_until IS NULL
                                  AND j.published_at IS NOT NULL AND nullif(btrim(j.external_post_id),'') IS NOT NULL
                                  AND nullif(btrim(j.published_url),'') IS NOT NULL AND wb.state='WRITTEN' AND wb.written_at IS NOT NULL
                                  AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id AND pa.finished_at IS NULL)
                                  AND NOT EXISTS(SELECT 1 FROM company_sheet_threads_parts pt WHERE pt.job_id=j.id AND pt.state<>'PUBLISHED')
                            )
                        )
                    )
                )
            )
            """,Boolean.class,w,source)))
            throw conflict("Chu kỳ cũ còn bài đang xử lý, lỗi hoặc chưa đối soát/ghi kết quả; chưa thể reset an toàn");
        Integer previous=db.queryForObject("SELECT count(*)::int FROM company_sheet_draft_rows WHERE source_id=?",Integer.class,source);
        if(previous==null || previous==0) throw conflict("Chu kỳ chưa nhập bài; không cần đăng lại");
        return previous;
    }

    private synchronized UUID remember(Ticket t){
        tickets.values().removeIf(v->!v.expires().isAfter(Instant.now()));
        if(tickets.size()>=256)tickets.remove(tickets.keySet().iterator().next());
        UUID id=UUID.randomUUID();tickets.put(id,t);return id;
    }
    private synchronized Ticket consume(UUID id,UUID w,UUID source,UUID actor){
        Ticket t=tickets.get(id);
        if(t==null || !t.workspace().equals(w) || !t.source().equals(source) || !t.actor().equals(actor))return null;
        tickets.remove(id);
        return t.expires().isAfter(Instant.now())?t:null;
    }
    private static ApiException conflict(String message){return new ApiException(HttpStatus.CONFLICT,message);}
}
