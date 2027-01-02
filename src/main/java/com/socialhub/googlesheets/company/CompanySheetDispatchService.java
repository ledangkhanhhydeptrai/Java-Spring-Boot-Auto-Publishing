package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.service.GoogleSheetsReadGuard;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.postapproval.service.interfaces.PostApprovalService;
import com.socialhub.publishingjob.service.interfaces.PublishingJobService;
import com.socialhub.security.AccessService;
import com.socialhub.threads.ThreadsPublishingService;
import com.socialhub.threads.CompanyThreadsRetryPolicy;
import com.socialhub.publishingjob.engine.FanpageQueueProcessor;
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

/** One active publication per source; confirmed receipts awaiting reauthorization remain review-only. No blind retries. */
@Service
public class CompanySheetDispatchService implements DisposableBean {
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetDispatchGuard guard;
    private final CompanySheetDiscoveryService discovery;
    private final PostApprovalService approvals;
    private final PublishingJobService jobs;
    private final ThreadsPublishingService publisher;
    private final FanpageQueueProcessor fanpage;
    private final CompanySheetGroupDispatch group;
    private final CompanySheetFailureWriteback failureWriteback;
    private final int fanpageCap;
    private final TransactionTemplate tx;
    private final int cap;
    @org.springframework.beans.factory.annotation.Autowired
    private CompanySheetTimeBackfill timeBackfill;
    @org.springframework.beans.factory.annotation.Autowired
    private CompanySheetThreadsVideoDrafts videoDrafts;
    @org.springframework.beans.factory.annotation.Autowired
    private CompanySheetDraftService draftRefresh;
    private final AtomicBoolean busy=new AtomicBoolean();
    private final CompanySheetScalePilot scalePilot;
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    public CompanySheetDispatchService(JdbcTemplate db,AccessService access,CompanySheetDispatchGuard guard,
        CompanySheetDiscoveryService discovery,PostApprovalService approvals,PublishingJobService jobs,
        ThreadsPublishingService publisher,FanpageQueueProcessor fanpage,CompanySheetGroupDispatch group,TransactionTemplate tx,
        CompanySheetFailureWriteback failureWriteback,
        @Value("${app.threads.multi-plan.max-per-24-hours:50}") int cap,
        @Value("${app.facebook.sheet-run.allocation-max-posts-per-day:10}") int fanpageCap,
        @Value("${app.company-sheet.scale-pilot.enabled:false}") boolean scaleEnabled,
        @Value("${app.company-sheet.scale-pilot.workers:2}") int scaleWorkers){
        this.db=db;this.access=access;this.guard=guard;this.discovery=discovery;this.approvals=approvals;
        this.jobs=jobs;this.publisher=publisher;this.fanpage=fanpage;this.group=group;this.failureWriteback=failureWriteback;this.tx=tx;this.cap=cap;this.fanpageCap=fanpageCap;
        this.scalePilot=new CompanySheetScalePilot(scaleEnabled,scaleWorkers,true,guard.enabled());
    }
    public record Request(Boolean enabled,Boolean confirmLive){}
    public record SourceStatus(UUID sourceId,String brand,boolean desiredEnabled,boolean liveAuthorized,String state,
        OffsetDateTime nextCheckAt,OffsetDateTime updatedAt,String targetPlatform,String stateLabel){
        public SourceStatus(UUID sourceId,String brand,boolean desiredEnabled,boolean liveAuthorized,String state,
            OffsetDateTime nextCheckAt,OffsetDateTime updatedAt,String targetPlatform){
            this(sourceId,brand,desiredEnabled,liveAuthorized,state,nextCheckAt,updatedAt,targetPlatform,
                CompanySheetStateLabels.label(state));
        }
    }
    public record ScaleStatus(boolean active,int maxConcurrentSources,boolean strictMapping){}
    public record MultiBrandStatus(boolean mappingRequired,boolean canEnable,boolean legacyGlobalMapping,
        boolean enabled,CompanySheetAccountMapping.AccountSource accountSource,List<CompanySheetAccountMapping.PoolAccount> accounts){}
    public record Report(boolean configured,List<SourceStatus> sources,ScaleStatus scalePilot,MultiBrandStatus multiBrand){}
    private record Source(UUID workspace,UUID source,UUID actor,boolean scanReady,String platform,String discoveryState,int scanErrors,boolean scanLimit){}
    private record Work(int row,UUID post,UUID job,String state,boolean mapped){}

    public Report report(UUID w){
        return report(w,null);
    }
    public Report report(UUID w,String brand){
        access.admin(w);
        String filter=CompanySheetBrandFilter.normalize(brand);
        // Filter only source snapshots; workspace-level guard and account-pool state remain global.
        var mode=guard.accountSource(w);
        boolean strict=mode==CompanySheetAccountMapping.AccountSource.SHEET_MAPPING;
        boolean poolEnabled=mode==CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL;
        var pool=guard.poolAccounts(w);
        // The shared pool remains serial until cross-source account reservation is validated.
        boolean parallel=scalePilot.active() && strict;
        return new Report(guard.anyEnabled(),List.copyOf(db.query("""
            SELECT s.id,s.brand_name,s.desired_enabled,coalesce(l.live_enabled,false),
                CASE WHEN NOT s.desired_enabled OR NOT coalesce(l.live_enabled,false) THEN 'PAUSED'
                     WHEN NOT (CASE WHEN s.target_platform='THREADS' THEN CAST(? AS boolean) WHEN s.target_platform='FACEBOOK_PAGE' THEN CAST(? AS boolean) ELSE CAST(? AS boolean) END) THEN 'WORKER_DISABLED'
                     WHEN dis.auto_enabled AND dis.actor_user_id=l.actor_user_id
                        AND (dis.last_scan_at IS NOT NULL OR dis.last_state='WAIT_SCAN' OR dis.lease_until>now())
                        AND dis.consecutive_errors=0 AND NOT dis.last_scan_limit_reached
                        AND NOT EXISTS(SELECT 1 FROM company_sheet_draft_rows d WHERE d.source_id=s.id AND NOT (
                            """ + CompanySheetSafeCancellation.ROW_PREDICATE + """
                            ) AND NOT EXISTS(
                            SELECT 1 FROM company_sheet_dispatch_jobs m JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
                            JOIN company_sheet_receipt_writeback wb ON wb.job_id=j.id AND wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number
                            WHERE m.source_id=d.source_id AND m.source_row_number=d.source_row_number AND j.status='PUBLISHED' AND wb.state='WRITTEN')
                            AND NOT EXISTS(SELECT 1 FROM company_sheet_group_tasks m JOIN group_publishing_tasks t ON t.id=m.task_id AND t.post_id=d.post_id
                            JOIN company_sheet_receipt_writeback wb ON wb.job_id=t.id AND wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number
                            WHERE m.source_id=d.source_id AND m.source_row_number=d.source_row_number AND t.status='PUBLISHED' AND wb.state='WRITTEN'))
                        THEN 'DISCOVERY_IDLE' ELSE l.state END,l.next_check_at,l.updated_at,s.target_platform,
                dis.last_state,coalesce(dis.lease_until>now(),false),dis.next_due_at,dis.updated_at
            FROM company_sheet_sources s LEFT JOIN company_sheet_dispatch_status l ON l.source_id=s.id
            LEFT JOIN company_sheet_discovery dis ON dis.source_id=s.id
            WHERE s.workspace_id=? AND s.archived_at IS NULL AND (CAST(? AS text) IS NULL OR s.brand_name=?) ORDER BY s.priority,s.created_at,s.id
            """,(rs,n)->{
                var view=CompanySheetDispatchDisplay.resolve(rs.getString(5),rs.getObject(6,OffsetDateTime.class),
                    rs.getObject(7,OffsetDateTime.class),rs.getString(9),rs.getBoolean(10),
                    rs.getObject(11,OffsetDateTime.class),rs.getObject(12,OffsetDateTime.class));
                return new SourceStatus(rs.getObject(1,UUID.class),rs.getString(2),rs.getBoolean(3),rs.getBoolean(4),
                    view.state(),view.nextCheckAt(),view.updatedAt(),rs.getString(8));
            },guard.enabled(),guard.fanpageEnabled()&&fanpage.companyReady(),group.configured(w),w,filter,filter)),
            new ScaleStatus(parallel,parallel?scalePilot.selectionLimit():1,strict),
            new MultiBrandStatus(strict,!poolEnabled && !guard.strictThreadsMapping() && guard.enabled()
                && pool.stream().anyMatch(CompanySheetAccountMapping.PoolAccount::connectionReady) && !hasLiveOrUnsettledThreads(w),
                guard.strictThreadsMapping(),strict||poolEnabled,mode,pool));
    }
    /** One-way, explicit workspace opt-in. It does not enable a source or create a job. */
    public Report enableMultiBrand(UUID w,Boolean confirm,Boolean confirmWorkspacePool){
        access.admin(w);
        if(!Boolean.TRUE.equals(confirm)||!Boolean.TRUE.equals(confirmWorkspacePool))
            throw CompanySheetDispatchGuard.conflict("WORKSPACE_POOL_CONFIRM_REQUIRED");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null) throw CompanySheetDispatchGuard.conflict("MAINTENANCE_ACTIVE");
            tx.executeWithoutResult(st->{
                access.admin(w);
                lockWorkspaceSources(w);
                if(guard.strictThreadsMapping()) throw CompanySheetDispatchGuard.conflict("LEGACY_MAPPING_ACTIVE");
                if(guard.accountSource(w)==CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL) return;
                if(guard.poolAccounts(w).stream().noneMatch(CompanySheetAccountMapping.PoolAccount::connectionReady))
                    throw CompanySheetDispatchGuard.conflict("WORKSPACE_POOL_NO_ACCOUNT");
                if(!guard.enabled()) throw CompanySheetDispatchGuard.conflict("PLATFORM_WORKER_DISABLED");
                if(hasLiveOrUnsettledThreads(w))
                    throw CompanySheetDispatchGuard.conflict("MULTIBRAND_REQUIRES_IDLE_THREADS");
                db.update("""
                    INSERT INTO company_sheet_multibrand_modes(workspace_id,enabled_by,account_source)
                    VALUES(?,?,'WORKSPACE_POOL') ON CONFLICT(workspace_id) DO UPDATE
                    SET account_source=excluded.account_source,enabled_by=excluded.enabled_by,enabled_at=now()
                    """,w,access.userId());
            });
            return report(w);
        }
    }
    private void lockWorkspaceSources(UUID w){
        // Shared order for activation and start/pause, including a workspace with zero sources.
        if(db.query("SELECT id FROM workspaces WHERE id=? FOR NO KEY UPDATE",(rs,n)->rs.getObject(1,UUID.class),w).size()!=1)
            throw new ApiException(HttpStatus.NOT_FOUND,"Không tìm thấy workspace");
        db.query("SELECT id FROM company_sheet_sources WHERE workspace_id=? ORDER BY id FOR UPDATE",(rs,n)->rs.getObject(1,UUID.class),w);
    }
    private boolean hasLiveOrUnsettledThreads(UUID w){
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(
                SELECT 1 FROM company_sheet_sources s
                LEFT JOIN company_sheet_dispatch_status l ON l.source_id=s.id
                LEFT JOIN company_sheet_discovery dis ON dis.source_id=s.id
                WHERE s.workspace_id=? AND s.archived_at IS NULL AND s.target_platform='THREADS'
                  AND (s.desired_enabled OR coalesce(l.live_enabled,false)
                       OR (dis.lease_token IS NOT NULL AND dis.lease_until>now())
                       OR EXISTS(
                         SELECT 1 FROM company_sheet_dispatch_jobs m
                         JOIN publishing_jobs j ON j.id=m.job_id
                         LEFT JOIN company_sheet_receipt_writeback wb
                           ON wb.source_id=m.source_id AND wb.source_row_number=m.source_row_number AND wb.job_id=j.id
                         WHERE m.source_id=s.id
                           AND (j.status IS DISTINCT FROM 'PUBLISHED'
                             OR nullif(btrim(j.published_url),'') IS NULL
                             OR wb.state IS DISTINCT FROM 'WRITTEN')))
            )
            """,Boolean.class,w));
    }

    /** A separate explicit opt-in to publish; discovery authorization alone is never sufficient. */
    public Report configure(UUID w,UUID source,Request request){
        access.admin(w);
        if(request==null || request.enabled()==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Thiếu enabled");
        boolean enable=request.enabled();
        if(enable && (!Boolean.TRUE.equals(request.confirmLive()) || !guard.anyEnabled()))
            throw CompanySheetDispatchGuard.conflict("Cần bật cấu hình worker và confirmLive=true");
        UUID actor=access.userId();
        tx.executeWithoutResult(st->{
            access.admin(w);
            lockWorkspaceSources(w);
            if(enable && !guard.strictThreadsMapping(w)) {
                Integer liveThreads=db.queryForObject("""
                    SELECT count(*)::int FROM company_sheet_sources s
                    WHERE s.workspace_id=? AND s.archived_at IS NULL AND s.target_platform='THREADS'
                      AND (s.desired_enabled OR CAST(? AS uuid) IS NULL OR s.id=?)
                      AND (CAST(? AS uuid) IS NULL OR EXISTS(
                           SELECT 1 FROM company_sheet_sources requested
                           WHERE requested.workspace_id=s.workspace_id AND requested.id=? AND requested.archived_at IS NULL AND requested.target_platform='THREADS'))
                    """,Integer.class,w,source,source,source,source);
                if(liveThreads!=null && liveThreads>1) throw CompanySheetDispatchGuard.conflict("ACCOUNT_MAPPING_REQUIRED_FOR_MULTI_BRAND");
            }
            var ids=db.query("SELECT id FROM company_sheet_sources WHERE workspace_id=? AND archived_at IS NULL"+(source==null?"":" AND id=?")+" ORDER BY id FOR UPDATE",
                (rs,n)->rs.getObject(1,UUID.class),source==null?new Object[]{w}:new Object[]{w,source});
            if(ids.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND,"Không tìm thấy Sheet");
            for(UUID id:ids){
                String platform=db.queryForObject("SELECT target_platform FROM company_sheet_sources WHERE id=?",String.class,id);
                if(enable&&(!guard.enabled(platform)||("FACEBOOK_PAGE".equals(platform)&&!fanpage.companyReady())||("FACEBOOK_GROUP".equals(platform)&&!group.configured(w))))
                    throw CompanySheetDispatchGuard.conflict("PLATFORM_WORKER_DISABLED");
                boolean resuming=enable&&!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM company_sheet_dispatch_status
                        WHERE source_id=? AND live_enabled)
                    """,Boolean.class,id));
                db.update("UPDATE company_sheet_sources SET desired_enabled=?,updated_at=now() WHERE id=? AND workspace_id=?",enable,id,w);
                // Leave discovery authorization intact when pausing so published receipts can finish.
                if(enable) {
                    discovery.configure(w,id,new CompanySheetDiscoveryService.Request(true));
                    if(resuming) {
                        discovery.retryAfterResume(id,actor);
                        // Explicit resume permits one fresh receipt validation, not a new publication.
                        // The writeback worker still verifies exact receipt, source fingerprint and cells.
                        db.update("""
                            UPDATE company_sheet_receipt_writeback wb
                            SET state='RETRY',next_due_at=now(),updated_at=now()
                            WHERE wb.source_id=? AND wb.state='REVIEW'
                              AND wb.written_at IS NULL AND (
                                EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m
                                    JOIN publishing_jobs j ON j.id=m.job_id
                                    WHERE m.source_id=wb.source_id AND m.source_row_number=wb.source_row_number
                                      AND m.job_id=wb.job_id AND j.status='PUBLISHED')
                                OR EXISTS(SELECT 1 FROM company_sheet_group_tasks m
                                    JOIN group_publishing_tasks t ON t.id=m.task_id
                                    WHERE m.source_id=wb.source_id AND m.source_row_number=wb.source_row_number
                                      AND m.task_id=wb.job_id AND t.status='PUBLISHED'))
                            """,id);
                    }
                }
                db.update("""
                    INSERT INTO company_sheet_dispatch_status(source_id,live_enabled,actor_user_id,state,next_check_at)
                    VALUES(?,?,?,?,now()) ON CONFLICT(source_id) DO UPDATE SET live_enabled=excluded.live_enabled,
                    actor_user_id=excluded.actor_user_id,state=excluded.state,next_check_at=now(),updated_at=now()
                    """,id,enable,actor,enable?"WAIT_SCAN":"PAUSED");
            }
        });
        return report(w);
    }

    @Scheduled(initialDelay=45000,fixedDelay=15000)
    public void tick(){
        if(!guard.anyEnabled() || !busy.compareAndSet(false,true)) return;
        try {executor.submit(()->{
            try(var lease=MaintenanceGate.tryEnter()){
                if(lease!=null) cycle();
            } catch(Exception e){LoggerFactory.getLogger(getClass()).warn("Company dispatch tick failed: {}",e.getClass().getSimpleName());}
            finally{busy.set(false);}
        });}catch(RejectedExecutionException e){busy.set(false);}
    }
    private void cycle() throws Exception {
        // Global session lock serializes dispatch across API instances, not across unrelated legacy workers.
        try(var connection=Objects.requireNonNull(db.getDataSource()).getConnection()){
            try(var ps=connection.prepareStatement("SELECT pg_try_advisory_lock(830154374)");var rs=ps.executeQuery()){
                if(!rs.next()||!rs.getBoolean(1)) return;
            }
            try{
                // Legacy mode retains strict platform priority; mapped Threads sources get independent due times.
                var selected=db.query("""
                    WITH ranked AS (
                        SELECT s.workspace_id,s.id,dis.actor_user_id,l.next_check_at,l.updated_at AS dispatch_updated_at,s.target_platform,
                            (dis.last_scan_at IS NOT NULL AND NOT dis.last_scan_limit_reached AND dis.consecutive_errors=0 AND dis.last_state NOT IN ('WAIT_GOOGLE_READ_QUOTA','WAIT_ORDER_HEAD_QUOTA')) AS scan_ready,
                            dis.last_state,dis.consecutive_errors,dis.last_scan_limit_reached,
                            CASE WHEN s.target_platform='THREADS' AND (? OR EXISTS(
                                SELECT 1 FROM company_sheet_multibrand_modes mode WHERE mode.workspace_id=s.workspace_id
                            )) THEN 1 ELSE
                            row_number() OVER(PARTITION BY s.workspace_id,s.target_platform ORDER BY s.priority,s.created_at,s.id) END AS rn
                        FROM company_sheet_sources s JOIN company_sheet_discovery dis ON dis.source_id=s.id
                        JOIN company_sheet_dispatch_status l ON l.source_id=s.id AND l.live_enabled AND l.actor_user_id=dis.actor_user_id
                        WHERE ((s.target_platform='THREADS' AND ?) OR (s.target_platform='FACEBOOK_PAGE' AND ?) OR (s.target_platform='FACEBOOK_GROUP' AND ?)) AND s.desired_enabled AND dis.auto_enabled AND (
                            dis.last_cycle_at IS NULL OR dis.last_scan_limit_reached OR dis.consecutive_errors>0 OR EXISTS(
                                SELECT 1 FROM company_sheet_draft_rows d WHERE d.source_id=s.id AND NOT (
                            """ + CompanySheetSafeCancellation.ROW_PREDICATE + """
                            ) AND NOT EXISTS(
                                    SELECT 1 FROM company_sheet_dispatch_jobs m JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
                                    JOIN company_sheet_receipt_writeback wb ON wb.job_id=j.id AND wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number
                                    WHERE m.source_id=d.source_id AND m.source_row_number=d.source_row_number AND j.status='PUBLISHED'
                                      AND wb.state='WRITTEN') AND NOT EXISTS(
                                    SELECT 1 FROM company_sheet_group_tasks m JOIN group_publishing_tasks t ON t.id=m.task_id AND t.post_id=d.post_id
                                    JOIN company_sheet_receipt_writeback wb ON wb.job_id=t.id AND wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number
                                    WHERE m.source_id=d.source_id AND m.source_row_number=d.source_row_number AND t.status='PUBLISHED' AND wb.state='WRITTEN')))
                    ) SELECT workspace_id,id,actor_user_id,scan_ready,target_platform,last_state,consecutive_errors,last_scan_limit_reached FROM ranked WHERE rn=1 AND next_check_at<=now()
                    ORDER BY next_check_at,dispatch_updated_at,id LIMIT ?
                    """,(rs,n)->new Source(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getBoolean(4),rs.getString(5),rs.getString(6),rs.getInt(7),rs.getBoolean(8)),guard.strictThreadsMapping(),guard.enabled(),guard.fanpageEnabled()&&fanpage.companyReady(),guard.groupEnabled(),scalePilot.selectionLimit());
                var batch=scalePilot.batch(selected,Source::workspace,Source::platform,guard::sheetMappingRequired);
                if(batch.size()==1) process(batch.getFirst());
                else if(!batch.isEmpty()) {
                    // Keep the existing global session lock and outer maintenance lease until every
                    // source finishes. Executor.close waits even if the coordinator is interrupted.
                    // Existing per-identity claim/quota checks still guard every publishing request.
                    try(var workers=Executors.newFixedThreadPool(batch.size())) {
                        var tasks=batch.stream().<Callable<Void>>map(source -> () -> {
                            try(var lease=MaintenanceGate.tryEnter()) { if(lease!=null) process(source); }
                            return null;
                        }).toList();
                        for(var task:workers.invokeAll(tasks)) {
                            try { task.get(); } catch(ExecutionException failure) {
                                LoggerFactory.getLogger(getClass()).warn("Company scale source failed: {}",failure.getCause().getClass().getSimpleName());
                            }
                        }
                    }
                }
            }finally{try(var ps=connection.prepareStatement("SELECT pg_advisory_unlock(830154374)")){ps.execute();}}
        }
    }
    private void process(Source s){
        var previous=SecurityContextHolder.getContext();
        try{
            String role=db.queryForObject("SELECT role FROM users WHERE id=?",String.class,s.actor());
            if(role==null||role.isBlank()){state(s,"AUTH_REQUIRED",120);return;}
            var context=SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(s.actor().toString(),null,List.of(new SimpleGrantedAuthority("ROLE_"+role))));
            SecurityContextHolder.setContext(context);access.admin(s.workspace());
            if(!s.scanReady()){state(s,CompanySheetDiagnostics.dispatchWait(s.discoveryState(),s.scanErrors(),s.scanLimit()),30);return;}
            if("FACEBOOK_GROUP".equals(s.platform())){state(s,group.run(s.workspace(),s.source()),60);return;}
            boolean threads="THREADS".equals(s.platform());
            // Snapshot BEFORE selection: a lower row imported concurrently must not be
            // mistaken for one already considered in this pass.
            Set<Integer> previouslyBound=threads?Set.copyOf(db.queryForList(
                "SELECT source_row_number FROM company_sheet_draft_rows WHERE source_id=?",Integer.class,s.source())):Set.of();
            // A skip is local to this pass; re-read earlier non-publishable rows on the next pass.
            // Reconcile existing uncertain/finished jobs first (no new publish).
            // DRAFT and PENDING candidates then compete in physical sheet row order.
            int afterSkippedRow=0;
            boolean onlyCompleted=true;
            boolean timeLookupUsed=false;
            boolean heldTarget=false;
            while(true){
                var rows=db.query("""
                    SELECT d.source_row_number,d.post_id,j.id,
                        CASE WHEN d.post_id IS NULL THEN 'REVIEW'
                             WHEN j.id IS NULL THEN 'DRAFT'
                             WHEN j.status='PUBLISHED' AND nullif(btrim(j.published_url),'') IS NULL THEN 'MISSING_LINK'
                             WHEN j.status='PUBLISHED' AND wb.state IN ('REVIEW','AUTH_REQUIRED') THEN 'WRITEBACK_REVIEW'
                             WHEN j.status='PUBLISHED' THEN 'WAIT_WRITEBACK' ELSE j.status END,
                        m.job_id IS NOT NULL AND m.job_id=j.id
                    FROM company_sheet_draft_rows d
                    JOIN company_sheet_sources s ON s.id=d.source_id
                    LEFT JOIN publishing_jobs j ON j.post_id=d.post_id
                    LEFT JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
                    LEFT JOIN company_sheet_receipt_writeback wb ON wb.source_id=d.source_id AND wb.source_row_number=d.source_row_number AND wb.job_id=j.id
                    WHERE d.source_id=? AND d.hold_reason IS NULL AND NOT coalesce(j.status='PUBLISHED' AND wb.state='WRITTEN' AND m.job_id=j.id,false)
                    AND NOT coalesce((
                    """ + CompanySheetDeferredPermalink.PREDICATE + " OR (" + CompanySheetUnavailableAccount.HELD_JOB + ") OR (" + CompanySheetSafeCancellation.PREDICATE + """
                    )),false)
                    AND (NOT ? OR j.id IS NOT NULL OR d.post_id IS NULL OR d.source_row_number>?)
                    ORDER BY CASE WHEN ? AND (j.id IS NULL AND d.post_id IS NOT NULL OR j.status='PENDING') THEN 1 ELSE 0 END,
                             d.source_row_number,j.id LIMIT 2
                    """,(rs,n)->new Work(rs.getInt(1),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getBoolean(5)),s.source(),threads,afterSkippedRow,threads);
                if(rows.isEmpty()){
                    // Holds remain excluded from publishing; distinguish their reasons for display only.
                    Set<String> holdReasons=Set.copyOf(db.queryForList(
                        "SELECT DISTINCT hold_reason FROM company_sheet_draft_rows WHERE source_id=? AND hold_reason IS NOT NULL",
                        String.class,s.source()));
                    boolean deferred=threads && Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM company_sheet_draft_rows d
                          JOIN company_sheet_sources s ON s.id=d.source_id
                          JOIN publishing_jobs j ON j.post_id=d.post_id
                          JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
                          WHERE d.source_id=? AND d.hold_reason IS NULL AND (
                        """ + CompanySheetDeferredPermalink.PREDICATE + """
                        ))
                        """,Boolean.class,s.source()));
                    boolean accountHeld=heldTarget || (threads && Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM company_sheet_draft_rows d
                          JOIN company_sheet_sources s ON s.id=d.source_id
                          JOIN publishing_jobs j ON j.post_id=d.post_id
                          JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id AND m.source_row_number=d.source_row_number
                          WHERE d.source_id=? AND d.hold_reason IS NULL AND (
                        """ + CompanySheetUnavailableAccount.HELD_JOB + """
                        ))
                        """,Boolean.class,s.source())));
                    state(s,idleState(holdReasons,deferred,accountHeld,afterSkippedRow,onlyCompleted),
                        (deferred||accountHeld)?120:30);return;
                }
                Work work=rows.getFirst();
                if((rows.size()>1 && work.row()==rows.get(1).row()) || (threads && work.post()!=null
                        && Boolean.TRUE.equals(db.queryForObject("SELECT count(*)>1 FROM publishing_jobs WHERE post_id=?",Boolean.class,work.post())))){
                    state(s,"MULTIPLE_JOBS_REVIEW",120);return;
                }
                if(work.job()!=null && !work.mapped()){state(s,"UNMANAGED_JOB_REVIEW",120);return;}
                if(threads && "PROCESSING".equals(work.state()) && work.mapped() && com.socialhub.threads.CompanyThreadsLongText.exists(db,work.job())){
                    // An expired multipart claim is ambiguous. Do not publish again.
                    tx.executeWithoutResult(st->{
                        if(db.update("""
                            UPDATE publishing_jobs j SET status='NEEDS_REVIEW',last_error='Long Threads part lease expired; verify outcome',
                              locked_until=NULL,next_retry_at=NULL
                            WHERE j.id=? AND j.status='PROCESSING' AND j.locked_until<now()-interval '5 minutes'
                              AND EXISTS(SELECT 1 FROM company_sheet_threads_parts lp WHERE lp.job_id=j.id
                                AND lp.state='PROCESSING' AND lp.attempt_number=j.attempt_count)
                            """,work.job())==1){
                            db.update("UPDATE company_sheet_threads_parts SET state='REVIEW' WHERE job_id=? AND state='PROCESSING'",work.job());
                            db.update("UPDATE publishing_attempts SET status='UNKNOWN',error_message='Long Threads part lease expired; verify outcome',finished_at=now() WHERE publishing_job_id=? AND status='PROCESSING'",work.job());
                        }
                    });
                    state(s,"WAIT_PROCESSING_OR_REVIEW",60);return;
                }
                if("FACEBOOK_PAGE".equals(s.platform()) && "PROCESSING".equals(work.state()) && work.mapped()){
                    // A crash after claim is ambiguous; never retry. Lease + grace protects an in-flight request.
                    tx.executeWithoutResult(st->{
                        if(db.update("""
                            UPDATE publishing_jobs SET status='NEEDS_REVIEW',last_error='Company Fanpage lease expired; verify outcome',
                                locked_until=NULL,next_retry_at=NULL
                            WHERE id=? AND status='PROCESSING' AND attempt_count=1 AND locked_until<now()-interval '5 minutes'
                              AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs WHERE job_id=?)
                            """,work.job(),work.job())==1){
                            db.update("""
                                UPDATE publishing_attempts SET status='UNKNOWN',error_message='Company Fanpage lease expired; verify outcome',finished_at=now()
                                WHERE publishing_job_id=? AND attempt_number=1 AND status='PROCESSING'
                                """,work.job());
                        }
                    });
                    state(s,"WAIT_PROCESSING_OR_REVIEW",60);return;
                }
                if("FAILED".equals(work.state())){
                    failureWriteback.mark(s.workspace(),s.source(),work.row(),work.job(),false);
                    state(s,"REVIEW_FAILED",60);return;
                }
                if("PENDING".equals(work.state())){
                    if(threads && waitForBrandCooldown(s)) return;
                    if(threads && Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM publishing_jobs WHERE id=? AND next_retry_at>now())",Boolean.class,work.job()))){
                        state(s,"WAIT_ACCOUNT_OR_QUOTA",30);return;
                    }
                    if(threads && waitForEarlierApproval(s,work.row(),previouslyBound)) return;
                    dispatch(s,work.job());return;
                }
                if(threads && "NEEDS_REVIEW".equals(work.state()) && work.mapped()){
                    state(s,publisher.recoverCompanyUncertain(s.workspace(),work.job(),guard)
                        ?"WAIT_WRITEBACK":"REVIEW_NEEDS_REVIEW",60);return;
                }
                if("MISSING_LINK".equals(work.state())){
                    if(!"THREADS".equals(s.platform())){state(s,"REVIEW_MISSING_LINK",60);return;}
                    state(s,publisher.recoverCompanyPermalink(s.workspace(),work.job(),guard)?"WAIT_WRITEBACK":"REVIEW_MISSING_LINK",60);return;
                }
                if(!"DRAFT".equals(work.state())){state(s,work.state().equals("WAIT_WRITEBACK")?"WAIT_WRITEBACK":"REVIEW_"+work.state(),60);return;}
                if(threads && waitForBrandCooldown(s)) return;
                if(threads && CompanySheetDiscoveryRules.orderedHead(s.discoveryState())
                        && waitForEarlierApproval(s,work.row(),previouslyBound)) return;
                var draft=guard.draft(s.source(),work.row(),false);
                Optional<CompanySheetDispatchGuard.VerifiedSource> checked;
                var result=new java.util.concurrent.atomic.AtomicReference<CompanySheetCompletedDraftRules.Decision>();
                try { checked=threads?guard.verifyDraftSourceTarget(draft,result::set):Optional.of(guard.verifySourceTarget(draft)); }
                catch(ApiException error) {
                    if(threads) SheetCompletionView.observe(s.workspace(),s.source(),work.row(),draft.post(),draft.fingerprint(),null);
                    if(threads && error instanceof CompanySheetDispatchGuard.DraftRefreshRequired){
                        if(draftRefresh.refreshUnclaimedThreadsDraft(guard,draft)){
                            LoggerFactory.getLogger(getClass()).info("Company Sheet draft refreshed source={} row={} post={}",s.source(),work.row(),draft.post());
                            // Publish only on a later normal pass with fresh approval,
                            // media verification, account mapping and ordered-row checks.
                            state(s,"DRAFT_REFRESHED",1);return;
                        }
                        state(s,"WAIT_MEDIA",60);return;
                    }
                    if(threads && error.status==HttpStatus.CONFLICT && error.getMessage()!=null && Set.of("SOURCE_NOT_APPROVED","SOURCE_CHANGED_OR_INVALID",
                            "ACCOUNT_KEY_MISSING","ACCOUNT_KEY_INVALID_OR_CONFLICT","ACCOUNT_KEY_NOT_FOUND","PAGE_ID_MISMATCH").contains(error.getMessage())) {
                        // Strict order: changed/invalid eligible drafts and account errors still block.
                        LoggerFactory.getLogger(getClass()).info("Company Sheet draft deferred source={} row={} reason={}",s.source(),work.row(),error.getMessage());
                        state(s,error.getMessage(),15);return;
                    }
                    throw error;
                }
                if(checked.isEmpty()){
                    // Recheck that it is still exactly the same unclaimed, authorized DRAFT.
                    if(!guard.draft(s.source(),work.row(),false).equals(draft)) throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED");
                    if(work.row()<=afterSkippedRow) throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED");
                    afterSkippedRow=work.row();
                    var decision=result.get();
                    onlyCompleted &= decision==CompanySheetCompletedDraftRules.Decision.SKIP
                            || decision==CompanySheetCompletedDraftRules.Decision.INVALID_TIME;
                    if(decision==CompanySheetCompletedDraftRules.Decision.INVALID_TIME && !timeLookupUsed){
                        var repair=timeBackfill.repair(draft);
                        timeLookupUsed=repair!=CompanySheetTimeBackfill.Result.SKIPPED;
                        if(repair==CompanySheetTimeBackfill.Result.WRITTEN)
                            decision=CompanySheetCompletedDraftRules.Decision.SKIP;
                        if(Thread.currentThread().isInterrupted()) return;
                    }
                    SheetCompletionView.observe(s.workspace(),s.source(),work.row(),draft.post(),draft.fingerprint(),decision);
                    LoggerFactory.getLogger(getClass()).info("Company Sheet non-publishable DRAFT skipped source={} row={}",s.source(),work.row());
                    continue;
                }
                if(threads) SheetCompletionView.observe(s.workspace(),s.source(),work.row(),draft.post(),draft.fingerprint(),null);
                var verified=checked.get();
                String media=verified.media();
                if(threads && CompanySheetBrandAccounts.configured(db,s.source()) && !CompanySheetBrandAccounts.hasGroup(db,s.source())){
                    state(s,"BRAND_ACCOUNT_NOT_ASSIGNED",60);return;
                }
                var account=threads?choose(s.workspace(),s.source(),verified.targetExternalId()):chooseFanpage(s.workspace());
                if(account.isEmpty()){
                    // A verified explicit target can be held without changing its destination.
                    // Do not bypass unknown mapping, ordinary quotas or an empty workspace pool.
                    if(threads && verified.targetExternalId()!=null && unavailableTarget(s.workspace(),verified.targetExternalId())){
                        if(!guard.draft(s.source(),work.row(),false).equals(draft) || work.row()<=afterSkippedRow)
                            throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED");
                        afterSkippedRow=work.row();
                        heldTarget=true;
                        continue;
                    }
                    state(s,"WAIT_ACCOUNT_OR_QUOTA",60);return;
                }
                UUID a=account.get();
                if(threads && com.socialhub.threads.CompanyThreadsLongText.requiresParts(draft.content())
                    && !publisher.companyLongTextPermission(s.workspace(),a)){
                    state(s,"THREADS_REPLY_PERMISSION_REQUIRED",120);return;
                }
                var preparedPlan=threads?videoDrafts.prepare(draft,media):null;
                if(threads && preparedPlan.revisionRecovery()){
                    // Current approval, fingerprint, content, target and media bindings must still
                    // match the original verified draft; never create a job from a stale approval.
                    if(!guard.draft(s.source(),work.row(),false).equals(draft)
                            || !guard.verifyDraftSourceTarget(draft).equals(Optional.of(verified)))
                        throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED_OR_INVALID");
                }
                var videoPlan=threads && preparedPlan.revisionRecovery()
                        ?videoDrafts.verifyRecoveredRevisions(draft,preparedPlan):preparedPlan;
                // Check the live upper rows after potentially slow media preparation,
                // just before binding a new job. Exact source checks at claim remain.
                if(threads && waitForEarlierApproval(s,work.row(),previouslyBound)) return;
                UUID job=Objects.requireNonNull(tx.execute(st->{
                    var locked=guard.draft(s.source(),work.row(),true);
                    if(!locked.equals(draft)) throw CompanySheetDispatchGuard.conflict("SOURCE_CHANGED");
                    if(threads) CompanySheetBrandAccounts.requireAccount(db,s.source(),a);
                    String jobMedia=threads?videoDrafts.apply(locked,videoPlan):media;
                    // Create the READY/APPROVED Post with the existing approval history service.
                    if(db.update("UPDATE posts SET status='READY' WHERE id=? AND workspace_id=? AND status='DRAFT' AND approval_status='NOT_SUBMITTED'",draft.post(),s.workspace())!=1)
                        throw CompanySheetDispatchGuard.conflict("POST_CHANGED");
                    approvals.submit(draft.post());approvals.approve(draft.post());
                    UUID id=("THREADS".equals(s.platform())?jobs.createCompanyThreads(draft.post(),a,OffsetDateTime.now()):jobs.createCompanyFanpage(draft.post(),a,OffsetDateTime.now())).id();
                    if(db.update("INSERT INTO company_sheet_dispatch_jobs(job_id,source_id,source_row_number,media_snapshot) VALUES(?,?,?,?)",id,s.source(),work.row(),jobMedia)!=1)
                        throw CompanySheetDispatchGuard.conflict("MAPPING_FAILED");
                    return id;
                }));
                // Commit job + source binding first. A crash before dispatch leaves a resumable PENDING job.
                dispatch(s,job);return;
            }
        }catch(GoogleSheetsReadGuard.ReadWait wait){
            state(s,"WAIT_GOOGLE_READ_QUOTA",CompanySheetDiscoveryRules.readDelay(wait.retryAfterSeconds()));
        }catch(ApiException e){
            if("THREADS".equals(s.platform()) && e instanceof com.socialhub.media.drive.DriveMediaCenterService.VideoRejected rejected
                    && "VIDEO_DURATION_EXCEEDED".equals(rejected.reason)){
                state(s,CompanySheetDiscoveryRules.ORDER_DURATION,CompanySheetDiscoveryRules.DURATION_RECHECK_SECONDS);
                return;
            }
            if ("THREADS".equals(s.platform()) && e instanceof com.socialhub.media.drive.DriveMediaCenterService.ImagePreparationDeferred image) {
                LoggerFactory.getLogger(getClass()).warn("Company dispatch image deferred source={} stage={} reason={} state={} retrySeconds={}",
                        s.source(),image.stage(),image.reason(),image.state(),image.retrySeconds());
                state(s,image.state(),image.retrySeconds());
                return;
            }
            String code=CompanySheetDiagnostics.dispatchFailure(e);
            if ("CHECK_REQUIRED".equals(code) || "WAIT_MEDIA_BUSY".equals(code) || "CHECK_HTTP_429".equals(code)
                    || "MEDIA_MAPPING_CHANGED".equals(code))
                LoggerFactory.getLogger(getClass()).warn("Company dispatch source {}: http={} type={} state={}",
                        s.source(),e.status.value(),e.getClass().getSimpleName(),code);
            if("WAIT_BRAND_COOLDOWN".equals(code) && waitForBrandCooldown(s)) return;
            // Pre-claim guard failures do not consume a publishing attempt.
            // Defer the same source head; no skip or approval override.
            int delay = "THREADS".equals(s.platform()) && CompanyThreadsRetryPolicy.isTransientGuard(e)
                    ? CompanyThreadsRetryPolicy.guardDeferSeconds(code) : 60;
            state(s,code,delay);
        }catch(RuntimeException e){state(s,"CHECK_REQUIRED",60);LoggerFactory.getLogger(getClass()).warn("Company dispatch source {}: {}",s.source(),e.getClass().getSimpleName());}
        finally{SecurityContextHolder.setContext(previous);}
    }
    private void dispatch(Source s,UUID job){
        String result="THREADS".equals(s.platform())?publisher.publishCompanySheet(job,guard).status():fanpage.publishCompanySheet(job,guard);
        if("THREADS".equals(s.platform()) && "PENDING".equals(result) && waitForBrandCooldown(s)) return;
        state(s,"PUBLISHED".equals(result)?"WAIT_WRITEBACK":"PENDING".equals(result)?"WAIT_ACCOUNT_OR_QUOTA":"REVIEW_"+result,15);
    }
    private Optional<UUID> chooseFanpage(UUID w){
        var ids=db.query("""
            WITH identities AS (SELECT DISTINCT ON(a.external_account_id) a.id,a.external_account_id FROM social_accounts a
              WHERE a.workspace_id=? AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND a.external_account_id ~ '^[0-9]+$'
              AND (SELECT count(*) FROM facebook_page_connections c WHERE c.social_account_id=a.id AND c.status='CONNECTED'
                AND nullif(btrim(c.access_token_encrypted),'') IS NOT NULL AND (c.token_expires_at IS NULL OR c.token_expires_at>now()))=1
              AND NOT EXISTS(SELECT 1 FROM facebook_page_connections c JOIN facebook_authorized_identities fi ON fi.workspace_id=a.workspace_id
                 AND fi.facebook_user_id=c.facebook_user_id WHERE c.social_account_id=a.id AND c.status='CONNECTED'
                 AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR fi.token_expires_at<=now()))
              ORDER BY a.external_account_id,a.id)
            SELECT i.id FROM identities i CROSS JOIN LATERAL (
              WITH js AS (SELECT j.id,j.status,j.published_at FROM social_accounts a JOIN publishing_jobs j ON j.social_account_id=a.id
                WHERE a.platform='FACEBOOK_PAGE' AND a.external_account_id=i.external_account_id),
              attempts AS (SELECT pa.publishing_job_id,pa.started_at FROM publishing_attempts pa JOIN js ON js.id=pa.publishing_job_id
                           WHERE pa.started_at>now()-interval '24 hours'),
              usage AS (SELECT started_at AS used_at FROM attempts UNION ALL SELECT published_at FROM js WHERE status='PUBLISHED'
                AND published_at>now()-interval '24 hours' AND NOT EXISTS(SELECT 1 FROM attempts a WHERE a.publishing_job_id=js.id))
              SELECT count(*) AS used,max(used_at) AS last_used FROM usage
            ) stats WHERE stats.used<? AND (stats.last_used IS NULL OR stats.last_used<=now()-interval '5 minutes')
              AND NOT EXISTS(SELECT 1 FROM social_accounts a JOIN publishing_jobs j ON j.social_account_id=a.id
                WHERE a.platform='FACEBOOK_PAGE' AND a.external_account_id=i.external_account_id AND j.status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW'))
            ORDER BY stats.last_used NULLS FIRST,stats.used,i.id LIMIT 1
            """,(rs,n)->rs.getObject(1,UUID.class),w,fanpageCap);
        return ids.stream().findFirst();
    }
    private Optional<UUID> choose(UUID w,UUID source,String targetExternalId){
        var ids=db.query("""
            WITH identities AS (SELECT DISTINCT ON(external_account_id) id,external_account_id FROM social_accounts a
              WHERE workspace_id=? AND platform='THREADS' AND status='CONNECTED' AND token_expires_at>now()
                AND (CAST(? AS text) IS NULL OR external_account_id=?)
                AND nullif(btrim(access_token_encrypted),'') IS NOT NULL
                AND external_account_id ~ '^[0-9]+$'
                AND """ + CompanySheetBrandAccounts.ALLOWED + """

                AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                    AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                ORDER BY external_account_id,id)
            SELECT i.id FROM identities i
            CROSS JOIN LATERAL (
              WITH js AS (SELECT j.id,j.status,j.published_at FROM social_accounts a JOIN publishing_jobs j ON j.social_account_id=a.id
                WHERE a.platform='THREADS' AND a.external_account_id=i.external_account_id),
              attempts AS (SELECT pa.publishing_job_id,pa.started_at FROM publishing_attempts pa JOIN js ON js.id=pa.publishing_job_id
                           WHERE pa.started_at>now()-interval '24 hours'),
              usage AS (SELECT started_at AS used_at FROM attempts UNION ALL SELECT published_at FROM js WHERE status='PUBLISHED'
                AND published_at>now()-interval '24 hours' AND NOT EXISTS(SELECT 1 FROM attempts a WHERE a.publishing_job_id=js.id))
              SELECT count(*) AS used,max(used_at) AS last_used FROM usage
            ) stats
            WHERE stats.used<? AND (stats.last_used IS NULL OR stats.last_used<=now()-interval '5 minutes')
              AND NOT EXISTS(SELECT 1 FROM social_accounts a JOIN publishing_jobs j ON j.social_account_id=a.id
                 WHERE a.platform='THREADS' AND a.external_account_id=i.external_account_id AND j.status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW')
                   AND NOT (j.status='PENDING' AND j.attempt_count=0 AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m WHERE m.job_id=j.id)))
              AND NOT EXISTS(SELECT 1 FROM social_accounts a JOIN threads_sheet_auto_runs r ON r.account_id=a.id
                 WHERE a.platform='THREADS' AND a.external_account_id=i.external_account_id AND r.state IN ('QUEUED','PREPARING','RUNNING'))
            ORDER BY stats.last_used NULLS FIRST,stats.used,i.id LIMIT 10
            """,(rs,n)->rs.getObject(1,UUID.class),w,targetExternalId,targetExternalId,source,cap);
        for(UUID id:ids){if(Thread.currentThread().isInterrupted())break;if(publisher.companyQuotaAvailable(w,id))return Optional.of(id);}
        return Optional.empty();
    }
    private boolean unavailableTarget(UUID workspace,String externalId){
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM social_accounts a
               WHERE a.workspace_id=? AND a.platform='THREADS' AND a.external_account_id=? AND
            """ + CompanySheetUnavailableAccount.ACCOUNT + ")",
            Boolean.class,workspace,externalId));
    }
    private boolean waitForEarlierApproval(Source s,int row,Set<Integer> previouslyBound){
        if(!discovery.waitForEarlierApproval(s.workspace(),s.source(),s.actor(),row,previouslyBound)) return false;
        // Align only this source with its blocking row's scheduled retry. Do not
        // occupy the account or modify other brands' due times or quota.
        db.update("""
                UPDATE company_sheet_dispatch_status l SET state=CASE WHEN d.last_state IN ('WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY')
                        THEN d.last_state ELSE 'WAIT_EARLIER_APPROVED_ROW' END,
                    next_check_at=CASE WHEN d.last_state IN ('WAIT_ORDER_HEAD','WAIT_ORDER_HEAD_QUOTA','WAIT_ORDER_HEAD_VIDEO_DURATION','WAIT_ORDER_HEAD_IMAGE_REJECTED','WAIT_ORDER_HEAD_IMAGE_IO','WAIT_ORDER_HEAD_IMAGE_BUSY')
                        THEN greatest(now()+interval '15 seconds',d.next_due_at)
                        ELSE now()+interval '60 seconds' END,updated_at=now()
                FROM company_sheet_discovery d WHERE d.source_id=l.source_id AND l.source_id=?
                    AND l.actor_user_id=? AND l.live_enabled
                """,s.source(),s.actor());
        return true;
    }
    private boolean waitForBrandCooldown(Source s){
        return Boolean.TRUE.equals(tx.execute(st->{
            // Serialize the cooldown due-time update with the goal configuration transaction.
            var locked=db.query("SELECT id FROM company_sheet_sources WHERE id=? AND workspace_id=? FOR UPDATE",
                (rs,n)->rs.getObject(1,UUID.class),s.source(),s.workspace());
            if(locked.isEmpty()) return false;
            OffsetDateTime next=CompanySheetPublishCooldown.nextDue(db,s.source());
            if(next==null) return false;
            db.update("UPDATE company_sheet_dispatch_status SET state='WAIT_BRAND_COOLDOWN',next_check_at=?,updated_at=now() WHERE source_id=? AND actor_user_id=? AND live_enabled=true",
                next,s.source(),s.actor());
            return true;
        }));
    }
    // Only called after runnable work has been exhausted. A proved published receipt
    // deferred for an unavailable account remains visible in the review counts, but
    // does not make the active source itself a missing-link review.
    static String idleState(Set<String> holdReasons,boolean deferred,boolean accountHeld,int afterSkippedRow,boolean onlyCompleted){
        if(holdReasons.contains("CROSS_SOURCE_DUPLICATE")) return "REVIEW_DUPLICATE_CONTENT";
        // Unknown future hold reasons must remain visible for review, not be mistaken for duplicates.
        if(holdReasons.stream().anyMatch(reason->!"ACCOUNT_DELETED_PUBLISHED".equals(reason)
            && !"ACCOUNT_DELETED_PENDING".equals(reason))) return "REVIEW_HELD_CONTENT";
        if(holdReasons.contains("ACCOUNT_DELETED_PENDING")) return "REVIEW_ACCOUNT_DELETED_PENDING";
        if(accountHeld) return "WAIT_ACCOUNT_OR_QUOTA";
        if(deferred) return "WAIT_NEW_CONTENT";
        // Historical marker only. Progress still requires its independent written-receipt proof.
        if(holdReasons.contains("ACCOUNT_DELETED_PUBLISHED")) return "SHEET_ACCOUNT_DELETED_PUBLISHED";
        return afterSkippedRow==0?"IDLE":onlyCompleted?"SHEET_CAUGHT_UP":"SHEET_COMPLETED_DRAFTS";
    }
    private void state(Source s,String value,int seconds){
        db.update("UPDATE company_sheet_dispatch_status SET state=?,next_check_at=now()+make_interval(secs=>?),updated_at=now() WHERE source_id=? AND actor_user_id=? AND live_enabled=true",value,seconds,s.source(),s.actor());
    }
    @Override public void destroy(){executor.shutdownNow();}
}
