package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Confirmed-result writeback only. Holds a DB row lock through bounded Google calls.
 * No publishing call, no job state transition, no retry of an actual social post.
 */
@Service
public class CompanySheetWritebackService implements DisposableBean {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetWritebackGoogle google;
    private final TransactionTemplate tx;
    private final boolean configured, worker;
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy=new AtomicBoolean();
    private boolean preferGroup;

    public CompanySheetWritebackService(JdbcTemplate db,AccessService access,CompanySheetWritebackGoogle google,
            TransactionTemplate tx,
            @Value("${app.company-sheet.writeback.enabled:false}") boolean enabled,
            @Value("${app.company-sheet.writeback.worker-enabled:false}") boolean workerEnabled,
            @Value("${app.runtime.role:api}") String role){
        this.db=db;this.access=access;this.google=google;this.tx=tx;
        configured=enabled;worker=enabled&&workerEnabled&&"api".equalsIgnoreCase(role);
    }
    private record Target(UUID workspace,UUID source,int row,String spreadsheet,int gid,String fingerprint,
                          UUID job,String externalId,String url,OffsetDateTime publishedAt,UUID actor,int attempts,String platform,String groupId){}
    public record Result(UUID sourceId,int row,UUID jobId,String state,int attempts,OffsetDateTime writtenAt){}
    public record Report(boolean configured,boolean workerConfigured,long written,long retry,long review,long authRequired){}

    private static final String SELECT="""
        SELECT s.workspace_id,s.id,d.source_row_number,s.spreadsheet_id,s.tab_gid,d.fingerprint,
               j.id,j.external_post_id,j.published_url,j.published_at,dis.actor_user_id,coalesce(w.attempts,0),s.target_platform,NULL::text
        FROM company_sheet_sources s
        JOIN company_sheet_draft_rows d ON d.source_id=s.id
        JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
        JOIN publishing_jobs j ON j.post_id=p.id
        JOIN company_sheet_dispatch_jobs cj ON cj.job_id=j.id AND cj.source_id=d.source_id AND cj.source_row_number=d.source_row_number
        JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id
        LEFT JOIN company_sheet_discovery dis ON dis.source_id=s.id
        LEFT JOIN company_sheet_receipt_writeback w ON w.source_id=s.id AND w.source_row_number=d.source_row_number
        WHERE s.archived_at IS NULL AND a.platform=s.target_platform AND s.target_platform IN ('THREADS','FACEBOOK_PAGE') AND j.status='PUBLISHED'
          AND j.published_at IS NOT NULL AND nullif(btrim(j.external_post_id),'') IS NOT NULL
          AND nullif(btrim(j.published_url),'') IS NOT NULL
          AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id AND other.id<>j.id)
        """;
    private static final String GROUP_SELECT="""
        SELECT s.workspace_id,s.id,d.source_row_number,s.spreadsheet_id,s.tab_gid,d.fingerprint,
               j.id,i.remote_post_id,j.published_url,j.published_at,dis.actor_user_id,coalesce(w.attempts,0),s.target_platform,g.external_group_id
        FROM company_sheet_sources s
        JOIN company_sheet_draft_rows d ON d.source_id=s.id
        JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
        JOIN company_sheet_group_tasks m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
        JOIN group_publishing_tasks j ON j.id=m.task_id AND j.post_id=p.id AND j.facebook_group_id=s.facebook_group_id
        JOIN facebook_groups g ON g.id=j.facebook_group_id AND g.workspace_id=s.workspace_id
        JOIN group_dispatch_inbox i ON i.task_id=j.id AND i.state='PUBLISHED' AND i.result_code='PROVIDER_CONFIRMED'
        JOIN group_dispatch_outbox o ON o.event_id=i.event_id AND o.task_id=j.id AND o.state='DIRECT_RESERVED'
        LEFT JOIN company_sheet_discovery dis ON dis.source_id=s.id
        LEFT JOIN company_sheet_receipt_writeback w ON w.source_id=s.id AND w.source_row_number=d.source_row_number
        WHERE s.archived_at IS NULL AND s.target_platform='FACEBOOK_GROUP' AND j.status='PUBLISHED' AND j.published_at IS NOT NULL
          AND nullif(btrim(j.published_url),'') IS NOT NULL
          AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=p.id AND other.id<>j.id)
          AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id)
        """;
    private List<Target> targets(boolean group,String suffix,Object... args){
        return db.query((group?GROUP_SELECT:SELECT)+suffix,(rs,n)->new Target(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getInt(3),
                rs.getString(4),rs.getInt(5),rs.getString(6),rs.getObject(7,UUID.class),rs.getString(8),
                rs.getString(9),rs.getObject(10,OffsetDateTime.class),rs.getObject(11,UUID.class),rs.getInt(12),rs.getString(13),rs.getString(14)),args);
    }
    public Report report(UUID workspace,UUID source){
        access.admin(workspace);
        if(!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM company_sheet_sources WHERE id=? AND workspace_id=? AND archived_at IS NULL)",
            Boolean.class,source,workspace))) throw new ApiException(HttpStatus.NOT_FOUND,"Không tìm thấy Sheet");
        return db.queryForObject("""
            SELECT count(*) FILTER(WHERE state='WRITTEN'),count(*) FILTER(WHERE state='RETRY'),
                count(*) FILTER(WHERE state='REVIEW'),count(*) FILTER(WHERE state='AUTH_REQUIRED')
            FROM company_sheet_receipt_writeback WHERE source_id=?
            """,(rs,n)->new Report(configured,worker,rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4)),source);
    }
    /** Internal discovery only. Queue a bounded page of receipts using the existing worker. */
    void queueObservedDrift(UUID workspace,UUID source,UUID actor,UUID claim,OffsetDateTime claimedAt,
                            List<CompanySheetDraftService.Finding> findings){
        if(!worker) return;
        access.admin(workspace);
        int queued=CompanySheetReceiptDrift.enqueue(db,workspace,source,actor,claim,claimedAt,findings);
        if(queued>0) LoggerFactory.getLogger(getClass()).info(
                "Company Sheet receipt recheck queued source={} rows={}",source,queued);
    }

    public Result write(UUID workspace,UUID source,int row,boolean confirmed){
        access.admin(workspace);
        if(!confirmed||row<2) throw new ApiException(HttpStatus.BAD_REQUEST,"Cần confirmWrite=true và row hợp lệ");
        if(!configured) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Company Sheet writeback chưa bật");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đang bảo trì");
            return Objects.requireNonNull(tx.execute(st->{
                // Explicit manual repair is only allowed when this source is paused.
                // Serialize with the source enable transition for this one receipt.
                var platforms=db.query("""
                        SELECT target_platform FROM company_sheet_sources
                        WHERE id=? AND workspace_id=? AND archived_at IS NULL AND desired_enabled=false FOR SHARE
                        """,(rs,n)->rs.getString(1),source,workspace);
                if(platforms.size()!=1) throw new ApiException(HttpStatus.CONFLICT,
                        "Tạm dừng đúng Sheet trước khi ghi lại kết quả đã đăng");
                boolean group="FACEBOOK_GROUP".equals(platforms.getFirst());
                var selected=targets(group," AND s.workspace_id=? AND s.id=? AND d.source_row_number=? FOR UPDATE OF d,j",workspace,source,row);
                if(selected.size()!=1) throw new ApiException(HttpStatus.CONFLICT,"Không có một kết quả PUBLISHED duy nhất");
                access.admin(workspace);
                return apply(selected.getFirst(),false);
            }));
        }
    }
    @Scheduled(initialDelay=30000,fixedDelay=15000)
    public void tick(){
        if(!worker||!busy.compareAndSet(false,true)) return;
        try{
            executor.submit(()->{
                try(var lease=MaintenanceGate.tryEnter()){
                    if(lease==null) return;
                    tx.executeWithoutResult(st->{
                        // Pausing new imports does not erase receipts already published.
                        // Explicit discovery authorization must still be active.
                        var query="""
                             AND dis.auto_enabled=true AND dis.actor_user_id IS NOT NULL
                             AND (w.source_id IS NULL OR (w.state='RETRY' AND w.next_due_at<=now()))
                             ORDER BY coalesce(w.next_due_at,j.published_at),s.id,d.source_row_number
                             LIMIT 1 FOR UPDATE OF d,j SKIP LOCKED
                             """;
                        preferGroup=!preferGroup;
                        var selected=targets(preferGroup,query);
                        if(selected.isEmpty())selected=targets(!preferGroup,query);
                        if(!selected.isEmpty()) automatic(selected.getFirst());
                    });
                }catch(RuntimeException ex){
                    LoggerFactory.getLogger(getClass()).warn("Company writeback tick failed: {}",ex.getClass().getSimpleName());
                }finally{busy.set(false);}
            });
        }catch(RejectedExecutionException ex){busy.set(false);}
    }
    private void automatic(Target t){
        var previous=SecurityContextHolder.getContext();
        try{
            var actors=db.query("""
                SELECT u.role FROM users u JOIN company_sheet_discovery dis ON dis.actor_user_id=u.id
                WHERE dis.source_id=? AND dis.auto_enabled=true AND u.id=?
                """,(rs,n)->rs.getString(1),t.source(),t.actor());
            if(actors.size()!=1||actors.getFirst()==null||actors.getFirst().isBlank()){save(t,"AUTH_REQUIRED");return;}
            var context=SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(t.actor().toString(),null,
                    List.of(new SimpleGrantedAuthority("ROLE_"+actors.getFirst()))));
            SecurityContextHolder.setContext(context);
            try{access.admin(t.workspace());}
            catch(ApiException ex){save(t,"AUTH_REQUIRED");return;}
            apply(t,true);
        }finally{SecurityContextHolder.setContext(previous);}
    }
    private Result apply(Target t,boolean automatic){
        String stage="RECEIPT";
        try{
            if(t.groupId()!=null){
                if(t.publishedAt()==null || !com.socialhub.grouppublishingtask.dispatch.GroupPublicationLink.matches(t.groupId(),t.url()))return review(t,"INVALID_RECEIPT");
            }else if(!CompanySheetReceiptRules.validReceipt(t.platform(),t.externalId(),t.url(),t.publishedAt())) return review(t,"INVALID_RECEIPT");
            stage="READ_GRID";
            String token=google.token(t.workspace());
            var grid=google.readReceipt(t.workspace(),t.spreadsheet(),t.gid(),t.row(),token);
            stage="HEADER";
            CompanySheetRows.validateHeader(grid.header());
            stage="PLAN";
            if(grid.timeMode()==CompanySheetWritebackGrid.TimeMode.UNSUPPORTED)
                return review(t,"UNSUPPORTED_TIME_FORMULA");
            var plan=plan(t,grid);
            if(plan.state()==CompanySheetReceiptRules.State.ALREADY_WRITTEN) return save(t,"WRITTEN");
            if(plan.state()==CompanySheetReceiptRules.State.WAIT_FORMULA_TIME) return save(t,"RETRY");
            if(plan.state()!=CompanySheetReceiptRules.State.READY) return review(t,plan.state().name());
            access.admin(t.workspace());
            // The exact receipt is row-locked; ensure no second job was added before the write.
            var still=targets(t.groupId()!=null," AND s.workspace_id=? AND s.id=? AND d.source_row_number=?",t.workspace(),t.source(),t.row());
            if(still.size()!=1||!still.getFirst().job().equals(t.job())) return review(t,"RECEIPT_SCOPE_CHANGED");
            if(automatic&&!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM company_sheet_discovery WHERE source_id=? AND auto_enabled=true AND actor_user_id=?)
                """,Boolean.class,t.source(),t.actor()))) return save(t,"AUTH_REQUIRED");
            if (plan.proposedCells().keySet().stream().anyMatch(key ->
                    grid.formulas().contains(key.charAt(0)-'A'))) return review(t,"RESULT_CELL_FORMULA");
            stage="WRITE_GRID";
            google.write(t.workspace(),t.spreadsheet(),t.gid(),t.row(),plan.proposedCells(),grid,token);
            stage="VERIFY_GRID";
            var check=google.readReceipt(t.workspace(),t.spreadsheet(),t.gid(),t.row(),token);
            CompanySheetRows.validateHeader(check.header());
            if(!check.layout().equals(grid.layout())) return review(t,"LAYOUT_CHANGED");
            if(check.timeMode()!=grid.timeMode()) return review(t,"TIME_MODE_CHANGED");
            var verified=plan(t,check);
            if(verified.state()==CompanySheetReceiptRules.State.WAIT_FORMULA_TIME) return save(t,"RETRY");
            return verified.state()==CompanySheetReceiptRules.State.ALREADY_WRITTEN
                    ?save(t,"WRITTEN"):review(t,"VERIFY_"+verified.state().name());
        }catch(IllegalArgumentException ex){
            String header=CompanySheetDiagnostics.headerCode(ex.getMessage());
            return review(t,header==null?"INVALID_"+stage:header);
        }
        catch(InterruptedException ex){Thread.currentThread().interrupt();return save(t,"RETRY");}
        catch(java.io.IOException ex){return save(t,"RETRY");}
        catch(ApiException ex){
            return save(t,(ex.status==HttpStatus.FORBIDDEN||ex.status==HttpStatus.UNAUTHORIZED)?"AUTH_REQUIRED":"RETRY");
        }
    }
    private Result review(Target t,String reason){
        LoggerFactory.getLogger(getClass()).warn("Company Sheet writeback source {} row={} job={} reason={}",
                t.source(),t.row(),t.job(),reason);
        return save(t,"REVIEW");
    }
    private CompanySheetReceiptRules.Result plan(Target t,CompanySheetWritebackGrid.Grid grid){
        if(grid.timeMode()==CompanySheetWritebackGrid.TimeMode.COMPANY_FORMULA)
            return CompanySheetReceiptRules.planFormulaTime(t.platform(),t.row(),t.fingerprint(),grid.row(),t.externalId(),t.url(),t.publishedAt(),t.groupId(),grid.timeReady());
        List<String> live=grid.row();
        return t.groupId()!=null?CompanySheetReceiptRules.planGroup(t.row(),t.fingerprint(),live,t.groupId(),t.url(),t.publishedAt())
            :CompanySheetReceiptRules.plan(t.platform(),t.row(),t.fingerprint(),live,t.externalId(),t.url(),t.publishedAt());
    }
    private Result save(Target t,String state){
        int attempts=Math.min(1000000,t.attempts()+1);
        int delay=Math.min(900,30*(1<<Math.min(5,attempts-1)));
        return db.queryForObject("""
            INSERT INTO company_sheet_receipt_writeback(source_id,source_row_number,job_id,state,attempts,next_due_at,written_at)
            VALUES(?,?,?,?,?,now()+make_interval(secs=>?),CASE WHEN ?='WRITTEN' THEN now() ELSE NULL END)
            ON CONFLICT(source_id,source_row_number) DO UPDATE SET job_id=excluded.job_id,state=excluded.state,
                attempts=excluded.attempts,next_due_at=excluded.next_due_at,
                written_at=CASE WHEN excluded.state='WRITTEN' AND company_sheet_receipt_writeback.state='WRITTEN'
                     AND company_sheet_receipt_writeback.job_id=excluded.job_id
                     THEN company_sheet_receipt_writeback.written_at ELSE excluded.written_at END,updated_at=now()
            RETURNING source_id,source_row_number,job_id,state,attempts,written_at
            """,(rs,n)->new Result(rs.getObject(1,UUID.class),rs.getInt(2),rs.getObject(3,UUID.class),
                rs.getString(4),rs.getInt(5),rs.getObject(6,OffsetDateTime.class)),
                t.source(),t.row(),t.job(),state,attempts,delay,state);
    }
    @Override public void destroy(){executor.shutdownNow();}
}
