package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsReadGuard;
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

/** Opt-in, restart-safe recurring scans. Only creates drafts via the existing validated import. */
@Service
public class CompanySheetDiscoveryService implements DisposableBean {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetSourceService sources;
    private final CompanySheetDraftService drafts;
    private final CompanySheetWritebackService writeback;
    private final TransactionTemplate tx;
    private final boolean configured;
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy=new AtomicBoolean();

    public CompanySheetDiscoveryService(JdbcTemplate db,AccessService access,CompanySheetSourceService sources,
            CompanySheetDraftService drafts,CompanySheetWritebackService writeback,TransactionTemplate tx,
            @Value("${app.company-sheet.discovery.enabled:false}") boolean discoveryEnabled,
            @Value("${app.company-sheet.draft-import.enabled:false}") boolean draftEnabled,
            @Value("${app.runtime.role:api}") String role) {
        this.db=db; this.access=access; this.sources=sources; this.drafts=drafts; this.writeback=writeback; this.tx=tx;
        this.configured=discoveryEnabled && draftEnabled && "api".equalsIgnoreCase(role);
    }
    public record Request(Boolean enabled) {}
    public record Status(UUID sourceId, boolean sourceEnabled, boolean autoEnabled, boolean workerConfigured,
            int nextRow, OffsetDateTime nextDueAt, OffsetDateTime lastScanAt, OffsetDateTime lastCycleAt,
            String state, int lastPageImported, boolean scanLimitReached, int consecutiveErrors,
            boolean dispatchIntegrated) {}
    private record Claim(UUID workspace,UUID source,UUID actor,int row,UUID token,int errors,OffsetDateTime claimedAt,String previousState) {}

    public Status status(UUID w,UUID source) {
        access.admin(w);
        var s=sources.get(w,source);
        boolean platformConfigured=configured && drafts.importEnabled(s.targetPlatform());
        var rows=db.query("""
                SELECT auto_enabled,next_row,next_due_at,last_scan_at,last_cycle_at,last_state,
                       last_page_imported,last_scan_limit_reached,consecutive_errors,
                       coalesce(lease_until>now(),false) AS active
                FROM company_sheet_discovery WHERE source_id=?
                """,(rs,n)->new Status(source,s.desiredEnabled(),rs.getBoolean(1),platformConfigured,rs.getInt(2),
                    rs.getObject(3,OffsetDateTime.class),rs.getObject(4,OffsetDateTime.class),
                    rs.getObject(5,OffsetDateTime.class),
                    "AUTH_REQUIRED".equals(rs.getString(6)) ? "AUTH_REQUIRED" :
                      !s.desiredEnabled() || !rs.getBoolean(1) ? "PAUSED" :
                      !platformConfigured ? "WORKER_DISABLED" : rs.getBoolean(10) ? "SCANNING" : rs.getString(6),
                    rs.getInt(7),rs.getBoolean(8),rs.getInt(9),false),source);
        return rows.isEmpty()?new Status(source,s.desiredEnabled(),false,platformConfigured,2,null,null,null,"NOT_AUTHORIZED",0,false,0,false):rows.getFirst();
    }

    /** Separate authorization is required: registry desired state alone cannot authorize a background import. */
    public Status configure(UUID w,UUID source,Request request) {
        access.admin(w);
        if(request==null || request.enabled()==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Thiếu enabled");
        boolean enable=request.enabled();
        UUID actor=access.userId();
        tx.executeWithoutResult(st->{
            access.admin(w);
            var locked=db.query("SELECT id FROM company_sheet_sources WHERE workspace_id=? AND id=? AND archived_at IS NULL FOR UPDATE",
                    (rs,n)->rs.getObject(1,UUID.class),w,source);
            if(locked.size()!=1) throw new ApiException(HttpStatus.NOT_FOUND,"Không tìm thấy Sheet");
            if(enable) {
                String platform=sources.get(w,source).targetPlatform();
                if (!drafts.importEnabled(platform))
                    throw new ApiException(HttpStatus.CONFLICT,"Draft import chưa bật cho nền tảng này");
                db.update("""
                        INSERT INTO company_sheet_discovery(source_id,actor_user_id,auto_enabled,last_state)
                        VALUES(?,?,true,'WAIT_SCAN')
                        ON CONFLICT(source_id) DO UPDATE SET actor_user_id=excluded.actor_user_id,
                          auto_enabled=true, next_due_at=now(), lease_token=NULL, lease_until=NULL,
                          next_row=CASE WHEN ? THEN 2 ELSE company_sheet_discovery.next_row END,
                          last_state='WAIT_SCAN',consecutive_errors=0,updated_at=now()
                        WHERE NOT company_sheet_discovery.auto_enabled
                           OR company_sheet_discovery.actor_user_id<>excluded.actor_user_id
                        """,source,actor,"THREADS".equals(platform));
            } else {
                db.update("""
                        UPDATE company_sheet_discovery SET auto_enabled=false,lease_token=NULL,lease_until=NULL,
                          last_state='PAUSED',updated_at=now() WHERE source_id=?
                        """,source);
            }
        });
        return status(w,source);
    }

    /** Explicit rescan of one already-authorized source. Does not enable LIVE, reset
     * jobs, change the actor, erase an error, or invalidate an active scan lease. */
    public Status rescan(UUID w, UUID source) {
        access.admin(w);
        try (var maintenance=MaintenanceGate.tryEnter()) {
            if(maintenance==null) throw new ApiException(HttpStatus.CONFLICT,"Backend đang bảo trì");
            tx.executeWithoutResult(st->{
                access.admin(w);
                var locked=db.query("SELECT id FROM company_sheet_sources WHERE workspace_id=? AND id=? AND archived_at IS NULL FOR UPDATE",
                        (rs,n)->rs.getObject(1,UUID.class),w,source);
                if(locked.size()!=1) throw new ApiException(HttpStatus.NOT_FOUND,"Không tìm thấy Sheet");
                var registered=sources.get(w,source);
                if(!configured || !drafts.importEnabled(registered.targetPlatform()))
                    throw new ApiException(HttpStatus.CONFLICT,"Worker quét chưa bật");
                if(!registered.desiredEnabled())
                    throw new ApiException(HttpStatus.CONFLICT,"Nguồn đang tạm dừng; bật lại tự động nếu được phép trước khi quét");
                // Serialize with claim() on the discovery row. Never clear a live lease.
                int changed=db.update("""
                    UPDATE company_sheet_discovery SET
                        next_row=CASE WHEN last_state IN ('WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY','WAIT_GOOGLE_READ_QUOTA') THEN next_row ELSE ? END,
                        next_due_at=CASE WHEN last_state IN ('WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_GOOGLE_READ_QUOTA') THEN next_due_at ELSE now() END,updated_at=now(),
                        last_state=CASE WHEN consecutive_errors=0 AND NOT last_scan_limit_reached
                            AND last_state NOT IN ('AUTH_REQUIRED','WAIT_MEDIA_INVALID','WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY','WAIT_GOOGLE_READ_QUOTA') THEN 'WAIT_SCAN' ELSE last_state END
                    WHERE source_id=? AND auto_enabled=true AND actor_user_id=?
                      AND lease_token IS NULL AND lease_until IS NULL
                    """,CompanySheetDiscoveryRules.FIRST_ROW,source,access.userId());
                if(changed!=1) throw new ApiException(HttpStatus.CONFLICT,
                    "Đang quét hoặc nguồn chưa được cấp quyền bởi tài khoản hiện tại; kiểm tra trạng thái trước khi thử lại");
            });
            // Only wake the existing single-flight worker after the rescan transaction commits.
            // If it is busy, the ordinary scheduled tick will pick up the due source.
            tick();
            return status(w,source);
        }
    }

    /** An explicit paused-to-live transition may wake a failed scan, without clearing its error guard. */
    void retryAfterResume(UUID source, UUID actor) {
        db.update("""
                UPDATE company_sheet_discovery SET next_due_at=now(),updated_at=now()
                WHERE source_id=? AND actor_user_id=? AND auto_enabled=true AND consecutive_errors>0
                  AND last_state NOT IN ('WAIT_ORDER_HEAD_QUOTA','WAIT_GOOGLE_READ_QUOTA')
                  AND (lease_until IS NULL OR lease_until<=now())
                """,source,actor);
    }

    /** Called only by the authorized Threads dispatcher. Never interrupt an active lease,
     * erase errors or override a media backoff at the same row. */
    boolean waitForEarlierApproval(UUID workspace,UUID source,UUID actor,int candidateRow,Set<Integer> previouslyBound) {
        if(candidateRow<=CompanySheetDiscoveryRules.FIRST_ROW) return false;
        // A durable earlier target is only a conservative STOP signal, never permission.
        // Until the targeted scan resolves it, avoid repeatedly reading the entire prefix.
        if(Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM company_sheet_discovery d JOIN company_sheet_sources s ON s.id=d.source_id
                    WHERE d.source_id=? AND s.workspace_id=? AND s.desired_enabled AND d.auto_enabled
                    AND d.actor_user_id=? AND d.next_row<?
                    AND d.last_state IN ('WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY'))
                """,Boolean.class,source,workspace,actor,candidateRow))) return true;
        Integer earlier=sources.earlierUnboundApproval(workspace,source,candidateRow,previouslyBound);
        if(earlier==null) return false;
        db.update("""
                UPDATE company_sheet_discovery d
                SET next_row=?,last_state='WAIT_ORDER_HEAD',
                    next_due_at=CASE WHEN d.last_state IN ('WAIT_MEDIA','WAIT_MEDIA_DEFERRED','WAIT_ORDER_HEAD',
                       'WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY','WAIT_GOOGLE_READ_QUOTA') THEN greatest(d.next_due_at,now())
                       ELSE least(d.next_due_at,now()) END,updated_at=now()
                FROM company_sheet_sources s
                WHERE s.id=d.source_id AND s.id=? AND s.workspace_id=? AND s.target_platform='THREADS'
                  AND s.desired_enabled AND d.auto_enabled AND d.actor_user_id=?
                  AND d.consecutive_errors=0 AND NOT d.last_scan_limit_reached
                  AND (d.lease_until IS NULL OR d.lease_until<=now())
                  AND (d.next_row<>? OR d.last_state NOT IN ('WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY'))
                """,earlier,source,workspace,actor,earlier);
        LoggerFactory.getLogger(getClass()).info("Company Sheet ordered wait source={} candidateRow={} earlierRow={}",source,candidateRow,earlier);
        return true;
    }

    @Scheduled(initialDelay=15000,fixedDelay=10000)
    public void tick() {
        if(!configured || !busy.compareAndSet(false,true)) return;
        try {
            executor.submit(()->{
                try(var lease=MaintenanceGate.tryEnter()) {
                    if(lease==null) return;
                    claim().ifPresent(this::scan);
                } catch(RuntimeException ex) {
                    LoggerFactory.getLogger(getClass()).warn("Company Sheet discovery tick failed: {}",ex.getClass().getSimpleName());
                } finally {busy.set(false);}
            });
        } catch(RejectedExecutionException ex) {busy.set(false);}
    }

    private Optional<Claim> claim() {
        UUID token=UUID.randomUUID();
        return db.query("""
                WITH picked AS (
                    SELECT d.source_id FROM company_sheet_discovery d
                    JOIN company_sheet_sources s ON s.id=d.source_id
                    WHERE d.auto_enabled=true AND s.desired_enabled=true AND d.next_due_at<=now()
                      AND (s.target_platform='THREADS' OR (s.target_platform='FACEBOOK_PAGE' AND ?) OR (s.target_platform='FACEBOOK_GROUP' AND ?))
                      AND (d.lease_until IS NULL OR d.lease_until<=now())
                    ORDER BY d.next_due_at,CASE WHEN d.last_state IN ('WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY') THEN 0 ELSE 1 END,s.priority,s.created_at,s.id
                    LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                )
                UPDATE company_sheet_discovery d SET lease_token=?,lease_until=now()+interval '20 minutes',
                    updated_at=now()
                FROM picked p,company_sheet_sources s
                WHERE d.source_id=p.source_id AND s.id=d.source_id
                RETURNING s.workspace_id,d.source_id,d.actor_user_id,d.next_row,d.lease_token,d.consecutive_errors,d.updated_at,d.last_state
                """,(rs,n)->new Claim(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),
                      rs.getInt(4),rs.getObject(5,UUID.class),rs.getInt(6),rs.getObject(7,OffsetDateTime.class),rs.getString(8)),drafts.importEnabled("FACEBOOK_PAGE"),drafts.importEnabled("FACEBOOK_GROUP"),token).stream().findFirst();
    }

    private void scan(Claim c) {
        var previous=SecurityContextHolder.getContext();
        String stage="AUTHORIZE";
        boolean ordered=CompanySheetDiscoveryRules.orderedHead(c.previousState());
        try {
            String role=db.queryForObject("SELECT role FROM users WHERE id=?",String.class,c.actor());
            if(role==null || role.isBlank()) throw new ApiException(HttpStatus.FORBIDDEN,"Không có quyền chạy tự động");
            var context=SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(c.actor().toString(),null,
                    List.of(new SimpleGrantedAuthority("ROLE_"+role))));
            SecurityContextHolder.setContext(context);
            access.admin(c.workspace());
            if(!sources.get(c.workspace(),c.source()).desiredEnabled()) { release(c); return; }
            stage="PREVIEW";
            var request=new CompanySheetDraftService.Request(c.row(),null,false);
            var p=ordered?drafts.previewOrderedHead(c.workspace(),c.source(),request):drafts.preview(c.workspace(),c.source(),request);
            // Reuse the actual, authorized full-row scan. No extra Google reads,
            // draft changes or publisher calls here. A failed repair enqueue must
            // not stop the import cursor or routine publishing.
            if ("THREADS".equals(p.targetPlatform())) {
                try {
                    writeback.queueObservedDrift(c.workspace(),c.source(),c.actor(),c.token(),c.claimedAt(),p.findings());
                } catch (RuntimeException unavailable) {
                    if (Thread.currentThread().isInterrupted()) throw unavailable;
                    LoggerFactory.getLogger(getClass()).warn("Company Sheet receipt recheck enqueue failed source={} type={}",
                            c.source(),unavailable.getClass().getSimpleName());
                }
            }
            // A page with no selected Threads rows already reads G:G for the
            // cursor below. Otherwise refresh informational counts only at cycle completion.
            // Counts are informational: a failed extra read must not block import.
            boolean cursorWillRead=!ordered && CompanySheetDiscoveryRules.seekNextApproval(p);
            int imported=0;
            int deferredMediaRows=0;
            int localVideoDeferredRows=0;
            Integer mediaResumeRow=null;
            boolean mediaUploadRetry=false;
            Integer durationBlockedRow=null;
            String imageWaitState=null;
            if(p.eligible()>0) {
                stage="CONFIRM_DRAFT";
                var confirmation=new CompanySheetDraftService.Request(c.row(),p.fingerprint(),true);
                var r=ordered?drafts.confirmOrderedHead(c.workspace(),c.source(),confirmation,c.token()):
                        drafts.confirmAutomatic(c.workspace(),c.source(),confirmation,c.token());
                imported=r.imported();
                deferredMediaRows=r.deferredMediaRows();
                localVideoDeferredRows=r.localVideoDeferredRows();
                mediaResumeRow=r.mediaResumeRow();
                mediaUploadRetry=r.mediaUploadRetry();
                durationBlockedRow=r.durationBlockedRow();
                imageWaitState=r.imageWaitState();
            }
            stage="ADVANCE_CURSOR";
            Integer nextRow=mediaResumeRow!=null?mediaResumeRow:p.nextRow();
            // Only optimize Threads, only after a page selected no new rows. Read the full G column,
            // not a sample; on any uncertain snapshot fall back to ordinary bounded pagination.
            if(cursorWillRead && nextRow!=null) {
                try {nextRow=sources.nextApprovedRow(c.workspace(),c.source(),nextRow);}
                catch(GoogleSheetsReadGuard.ReadWait wait) { throw wait; }
                catch(ApiException | IllegalArgumentException unavailable) {
                    if(Thread.currentThread().isInterrupted()) throw unavailable;
                    LoggerFactory.getLogger(getClass()).info("Company Sheet approval cursor fallback source={}",c.source());
                }
            }
            boolean keepHead=ordered && CompanySheetDiscoveryRules.keepOrderedHead(p,imported);
            var next=imageWaitState!=null?CompanySheetDiscoveryRules.imageBlockedCursor(mediaResumeRow,imageWaitState):durationBlockedRow!=null?CompanySheetDiscoveryRules.durationBlockedCursor(durationBlockedRow):keepHead?new CompanySheetDiscoveryRules.Cursor(c.row(),false,120):
                    CompanySheetDiscoveryRules.afterPage(nextRow);
            boolean localDeferral=CompanySheetDiscoveryRules.localDeferralInSweep(
                    c.previousState(),c.row(),localVideoDeferredRows);
            String state=imageWaitState!=null?imageWaitState:durationBlockedRow!=null?CompanySheetDiscoveryRules.ORDER_DURATION:keepHead?CompanySheetDiscoveryRules.ORDER_HEAD:p.sharedAccounts().isEmpty()&&p.sharedGroupAccounts().isEmpty()?"WAIT_ACCOUNT":
                    p.scanLimitReached()&&next.cycleComplete()?"SCAN_LIMIT":
                    mediaUploadRetry?"WAIT_DISCOVERY_ERROR":
                    localDeferral?CompanySheetDiscoveryRules.LOCAL_VIDEO_DEFERRED:
                    mediaResumeRow!=null?"WAIT_MEDIA":
                    deferredMediaRows>0?"WAIT_MEDIA_INVALID":
                    next.cycleComplete()?"WAIT_NEXT_CYCLE":"WAIT_NEXT_PAGE";
            // Generic provider/auth/media pending keeps the previous retry behavior.
            // An isolated local video failure leaves the row unbound and advances the
            // durable discovery cursor; the next full cycle rechecks it. Ordering still
            // blocks publication past an earlier unbound approved row.
            int delay=mediaUploadRetry?Math.max(120,next.delaySeconds()):
                    mediaResumeRow!=null?Math.max(15,next.delaySeconds()):next.delaySeconds();
            if(durationBlockedRow!=null) LoggerFactory.getLogger(getClass()).info(
                    "Company Sheet video duration hold source={} row={} retrySeconds={}",c.source(),durationBlockedRow,delay);
            if(keepHead) {
                var finding=p.findings().getFirst();
                LoggerFactory.getLogger(getClass()).info("Company Sheet ordered head source={} row={} decision={} reason={} retrySeconds={}",
                        c.source(),c.row(),finding.decision(),finding.reason(),delay);
            }
            if(mediaResumeRow!=null || mediaUploadRetry || localDeferral) LoggerFactory.getLogger(getClass()).info(
                    "Company Sheet incremental source={} imported={} resumeRow={} uploadRetry={} localVideoDeferred={} cycleComplete={}",
                    c.source(),imported,next.nextRow(),mediaUploadRetry,localVideoDeferredRows,next.cycleComplete());
            int advanced=db.update("""
                    UPDATE company_sheet_discovery SET next_row=?,
                      next_due_at=now()+make_interval(secs=>?),lease_token=NULL,lease_until=NULL,
                      last_scan_at=now(),last_cycle_at=CASE WHEN ? THEN now()
                        WHEN last_scan_limit_reached THEN NULL ELSE last_cycle_at END,
                      last_state=?,last_page_imported=?,last_scan_limit_reached=?,
                      consecutive_errors=0,updated_at=now()
                    WHERE source_id=? AND lease_token=? AND auto_enabled=true
                    """,next.nextRow(),delay,next.cycleComplete(),state,imported,p.scanLimitReached(),c.source(),c.token());
            if(advanced==1 && (imported>0 || (ordered&&!keepHead)) && "THREADS".equals(p.targetPlatform())) {
                // Wake only idle/waiting dispatch; never alter a cooldown, quota or review deadline.
                db.update("""
                        UPDATE company_sheet_dispatch_status SET next_check_at=least(next_check_at,now()),updated_at=now()
                        WHERE source_id=? AND actor_user_id=? AND live_enabled
                          AND state IN ('IDLE','WAIT_NEW_CONTENT','WAIT_SCAN','WAIT_DISCOVERY_ERROR',
                            'WAIT_EARLIER_APPROVED_ROW','WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY','SHEET_CAUGHT_UP','SHEET_COMPLETED_DRAFTS','SHEET_ACCOUNT_DELETED_PUBLISHED')
                        """,c.source(),c.actor());
            }
            // Informational read last: a quota refusal must not postpone a ready import.
            if(!ordered && !cursorWillRead && next.cycleComplete()) {
                try { sources.refreshApprovalCounts(c.workspace(),c.source()); }
                catch(RuntimeException unavailable) {
                    if(Thread.currentThread().isInterrupted()) return;
                    LoggerFactory.getLogger(getClass()).debug("Company Sheet source counts unavailable source={}",c.source());
                }
            }
        } catch(GoogleSheetsReadGuard.ReadWait wait) {
            int delay=CompanySheetDiscoveryRules.readDelay(wait.retryAfterSeconds());
            String state=ordered?CompanySheetDiscoveryRules.ORDER_QUOTA:CompanySheetDiscoveryRules.READ_QUOTA;
            tx.executeWithoutResult(st->{
                int changed=db.update("""
                    UPDATE company_sheet_discovery SET lease_token=NULL,lease_until=NULL,
                        next_due_at=greatest(next_due_at,now()+make_interval(secs=>?)),
                        last_state=?,updated_at=now()
                    WHERE source_id=? AND lease_token=? AND auto_enabled=true
                    """,delay,state,c.source(),c.token());
                // Same workspace uses the same dedicated identity (or ADC). Only
                // postpone due dates, preserve every actor, cursor, error and state.
                if(changed==1 && c.workspace().equals(wait.scope().workspace())) db.update("""
                    UPDATE company_sheet_discovery d SET next_due_at=greatest(d.next_due_at,now()+make_interval(secs=>?)),updated_at=now()
                    FROM company_sheet_sources s WHERE s.id=d.source_id AND s.workspace_id=? AND s.desired_enabled
                        AND d.auto_enabled AND d.source_id<>? AND d.lease_token IS NULL AND d.lease_until IS NULL
                    """,delay,c.workspace(),c.source());
            });
            LoggerFactory.getLogger(getClass()).info("Company Sheet read deferred source={} row={} state={} retrySeconds={}",c.source(),c.row(),state,delay);
        } catch(com.socialhub.media.drive.DriveMediaCenterService.MediaAdmissionBusy busy) {
            db.update("""
                    UPDATE company_sheet_discovery SET lease_token=NULL,lease_until=NULL,
                      next_due_at=now()+interval '60 seconds',last_state=?,updated_at=now()
                    WHERE source_id=? AND lease_token=? AND auto_enabled=true
                    """,ordered?CompanySheetDiscoveryRules.ORDER_HEAD:"WAIT_MEDIA_BUSY",c.source(),c.token());
            LoggerFactory.getLogger(getClass()).info("Company Sheet local media admission deferred source={} row={} retrySeconds=60",c.source(),c.row());
        } catch(CompanySheetDraftService.MediaPreparationPending pending) {
            db.update("""
                    UPDATE company_sheet_discovery SET lease_token=NULL,lease_until=NULL,
                      next_due_at=now()+interval '15 seconds',last_scan_at=now(),last_state=?,
                      consecutive_errors=0,updated_at=now()
                    WHERE source_id=? AND lease_token=? AND auto_enabled=true
                    """,ordered?CompanySheetDiscoveryRules.ORDER_HEAD:"WAIT_MEDIA",c.source(),c.token());
            LoggerFactory.getLogger(getClass()).info("Company Sheet discovery source {} waiting for media preparation",c.source());
        } catch(RuntimeException ex) {
            boolean denied=ex instanceof ApiException a && (a.status==HttpStatus.FORBIDDEN || a.status==HttpStatus.UNAUTHORIZED);
            int errors=Math.min(1000000,c.errors()+1);
            int http=ex instanceof ApiException a?a.status.value():0;
            String diagnostic=denied?"AUTH_REQUIRED":CompanySheetDiagnostics.scanFailure(stage,http,ex.getMessage());
            String failure=denied?diagnostic:ordered?CompanySheetDiscoveryRules.ORDER_HEAD:diagnostic;
            // Pause on authorization failure; never log content, media URLs, or tokens.
            db.update("""
                    UPDATE company_sheet_discovery SET lease_token=NULL,lease_until=NULL,
                       next_due_at=now()+make_interval(secs=>?),last_scan_at=now(),last_state=?,
                       consecutive_errors=?,auto_enabled=CASE WHEN ? THEN false ELSE auto_enabled END,
                       updated_at=now() WHERE source_id=? AND lease_token=?
                    """,CompanySheetDiscoveryRules.errorDelay(errors),failure,errors,denied,c.source(),c.token());
            LoggerFactory.getLogger(getClass()).warn("Company Sheet discovery source {} row={} failed: {} stage={} http={} reason={}",
                    c.source(),c.row(),ex.getClass().getSimpleName(),stage,http,diagnostic);
        } finally {SecurityContextHolder.setContext(previous);}
    }
    private void release(Claim c) {
        db.update("UPDATE company_sheet_discovery SET lease_token=NULL,lease_until=NULL,updated_at=now() WHERE source_id=? AND lease_token=?",c.source(),c.token());
    }
    @Override public void destroy(){executor.shutdownNow();}
}
