package com.socialhub.media.drive;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Durable media-only queue. A request does not grant access or authorize publishing. */
@Service
@ConditionalOnProperty(prefix="app.runtime",name="role",havingValue="api",matchIfMissing=true)
public class DriveMediaBackgroundService {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(DriveMediaBackgroundService.class);
    private static final int MAX_SOURCES=4000;
    // Dedicated namespace for this worker; separate from publishing and migration locks.
    private static final long WORKER_LOCK=0x5348445249564536L;
    private final JdbcTemplate db;
    private final AccessService access;
    private final DriveMediaCenterService media;
    private final TransactionTemplate tx;
    private final AtomicBoolean dispatching=new AtomicBoolean();
    private final ExecutorService executor=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"drive-media-background");t.setDaemon(true);return t;});
    @Value("${app.media.drive-center.enabled:false}") private boolean enabled;
    @Value("${app.media.drive-center.persistent-mapping-enabled:false}") private boolean mappingEnabled;
    @Value("${app.media.drive-center.background-worker-enabled:true}") private boolean workerEnabled;

    public DriveMediaBackgroundService(JdbcTemplate db,AccessService access,DriveMediaCenterService media,PlatformTransactionManager manager){
        this.db=db;this.access=access;this.media=media;this.tx=new TransactionTemplate(manager);
    }
    public record Start(List<String> urls,boolean confirmUpload) {}
    public record Item(String sourceUrl,String state,String note) {}
    public record Run(UUID runId,boolean active,int total,int queued,int running,int ready,int waiting,int failed,List<Item> items) {}
    private record Work(UUID run,UUID workspace,UUID owner,int ordinal,String url) {}

    private void check(UUID workspace){
        access.owner(workspace);
        if(!enabled||!mappingEnabled||!workerEnabled)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive background processing is disabled");
    }
    public Run start(UUID workspace,Start request){
        check(workspace);
        if(request==null||!request.confirmUpload()||request.urls()==null||request.urls().isEmpty()||request.urls().size()>MAX_SOURCES)
            throw new ApiException(HttpStatus.BAD_REQUEST,"Confirm upload for 1–4000 Drive sources");
        var sources=new LinkedHashSet<String>();long chars=0;
        for(String raw:request.urls()){
            if(raw==null||raw.length()>2048||raw.indexOf('\n')>=0||raw.indexOf('\r')>=0)throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Drive source URL");
            String url=raw.strip();
            try{if(DriveMediaPlan.parse(url).id()==null)throw new IllegalArgumentException();}
            catch(IllegalArgumentException e){throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Drive source URL");}
            chars+=url.length();if(chars>2_000_000)throw new ApiException(HttpStatus.BAD_REQUEST,"Drive source request too large");
            sources.add(url);
        }
        UUID owner=access.userId();
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            UUID run=tx.execute(status->{
                db.queryForObject("SELECT id FROM workspaces WHERE id=? FOR UPDATE",UUID.class,workspace);
                var active=db.queryForList("SELECT id FROM drive_media_background_runs WHERE workspace_id=? AND finished_at IS NULL",UUID.class,workspace);
                if(!active.isEmpty())throw new ApiException(HttpStatus.CONFLICT,"A Drive media run is already active; open its status instead");
                UUID id=UUID.randomUUID();
                db.update("INSERT INTO drive_media_background_runs(id,workspace_id,requested_by) VALUES (?,?,?)",id,workspace,owner);
                var args=new ArrayList<Object[]>();int ordinal=0;
                for(String url:sources)args.add(new Object[]{id,ordinal++,url});
                db.batchUpdate("INSERT INTO drive_media_background_items(run_id,ordinal,source_url) VALUES (?,?,?)",args);
                // Bounded history; retain the newest 10 completed runs, no mapping/job deletion.
                db.update("""
                    DELETE FROM drive_media_background_runs WHERE workspace_id=? AND finished_at IS NOT NULL
                      AND id NOT IN (SELECT id FROM drive_media_background_runs WHERE workspace_id=? AND finished_at IS NOT NULL ORDER BY created_at DESC,id LIMIT 10)
                    """,workspace,workspace);
                return id;
            });
            return read(workspace,Objects.requireNonNull(run),false);
        }
    }
    public Run latest(UUID workspace){
        check(workspace);
        var ids=db.queryForList("SELECT id FROM drive_media_background_runs WHERE workspace_id=? ORDER BY (finished_at IS NULL) DESC, created_at DESC,id LIMIT 1",UUID.class,workspace);
        return ids.isEmpty()?null:read(workspace,ids.getFirst(),false);
    }
    public Run status(UUID workspace,UUID run,boolean detail){check(workspace);return read(workspace,run,detail);}
    private record Count(String state,int count) {}
    private Run read(UUID workspace,UUID run,boolean detail){
        if(!detail){
            var counts=db.query("""
                SELECT i.state,count(*) FROM drive_media_background_items i JOIN drive_media_background_runs r ON r.id=i.run_id
                WHERE r.workspace_id=? AND r.id=? GROUP BY i.state
                """,(rs,n)->new Count(rs.getString(1),rs.getInt(2)),workspace,run);
            if(counts.isEmpty())throw new ApiException(HttpStatus.NOT_FOUND,"Drive media run not found");
            var byState=new HashMap<String,Integer>();for(Count count:counts)byState.put(count.state(),count.count());
            int queued=byState.getOrDefault("QUEUED",0),running=byState.getOrDefault("RUNNING",0);
            int ready=byState.getOrDefault("READY",0),waiting=byState.getOrDefault("WAITING",0),failed=byState.getOrDefault("FAILED",0);
            return new Run(run,queued+running>0,queued+running+ready+waiting+failed,queued,running,ready,waiting,failed,List.of());
        }
        var rows=db.query("""
            SELECT i.source_url,i.state,i.note FROM drive_media_background_items i
            JOIN drive_media_background_runs r ON r.id=i.run_id
            WHERE r.workspace_id=? AND r.id=? ORDER BY i.ordinal
            """,(rs,n)->new Item(rs.getString(1),rs.getString(2),rs.getString(3)),workspace,run);
        if(rows.isEmpty())throw new ApiException(HttpStatus.NOT_FOUND,"Drive media run not found");
        int q=0,r=0,ready=0,waiting=0,failed=0;
        for(Item item:rows)switch(item.state()){
            case "QUEUED"->q++;case "RUNNING"->r++;case "READY"->ready++;case "WAITING"->waiting++;case "FAILED"->failed++;
            default->throw new IllegalStateException("Unknown Drive queue state");
        }
        return new Run(run,q+r>0,rows.size(),q,r,ready,waiting,failed,List.copyOf(rows));
    }
    @Scheduled(fixedDelayString="${app.media.drive-center.background-poll-ms:2000}")
    public void dispatch(){
        if(!enabled||!mappingEnabled||!workerEnabled||!dispatching.compareAndSet(false,true))return;
        try{executor.execute(()->{try{tick();}catch(RuntimeException e){log.warn("[DRIVE BACKGROUND] Dispatcher failed: {}",e.getClass().getSimpleName());}finally{dispatching.set(false);}});}
        catch(RejectedExecutionException e){dispatching.set(false);}
    }
    @PreDestroy public void shutdown(){executor.shutdownNow();}
    private boolean lock(Connection c)throws SQLException{
        try(var s=c.prepareStatement("SELECT pg_try_advisory_lock(?)")){s.setLong(1,WORKER_LOCK);try(var r=s.executeQuery()){return r.next()&&r.getBoolean(1);}}
    }
    private void unlock(Connection c)throws SQLException{
        try(var s=c.prepareStatement("SELECT pg_advisory_unlock(?)")){s.setLong(1,WORKER_LOCK);try(var r=s.executeQuery()){if(!r.next()||!r.getBoolean(1))throw new SQLException("Drive worker lock was lost");}}
    }
    private void tick(){
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)return;
            // A dedicated session lock permits safe crash recovery across API instances. No long SQL transaction.
            try(Connection c=Objects.requireNonNull(db.getDataSource()).getConnection()){
                if(!lock(c))return;
                try{
                    Work work=tx.execute(status->{
                        // If the previous lock holder exited, never blindly retry its uncertain upload.
                        db.update("UPDATE drive_media_background_items SET state='FAILED',note='Interrupted worker; verify and retry explicitly',updated_at=now() WHERE state='RUNNING'");
                        finishRuns();
                        var jobs=db.query("""
                            SELECT r.id,r.workspace_id,r.requested_by,i.ordinal,i.source_url
                            FROM drive_media_background_runs r JOIN drive_media_background_items i ON i.run_id=r.id
                            WHERE r.finished_at IS NULL AND i.state='QUEUED'
                            ORDER BY r.last_claimed_at,r.created_at,r.id,i.ordinal LIMIT 1
                            FOR UPDATE OF i SKIP LOCKED
                            """,(rs,n)->new Work(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getInt(4),rs.getString(5)));
                        if(jobs.isEmpty())return null;
                        Work job=jobs.getFirst();
                        if(db.update("UPDATE drive_media_background_items SET state='RUNNING',note=NULL,updated_at=now() WHERE run_id=? AND ordinal=? AND state='QUEUED'",job.run(),job.ordinal())!=1)return null;
                        db.update("UPDATE drive_media_background_runs SET last_claimed_at=now() WHERE id=?",job.run());
                        return job;
                    });
                    if(work!=null)process(work);
                }finally{
                    try{unlock(c);}catch(SQLException e){try{c.abort(Runnable::run);}catch(SQLException suppressed){e.addSuppressed(suppressed);}throw e;}
                }
            }catch(SQLException e){log.warn("[DRIVE BACKGROUND] Database worker lock unavailable");}
        }
    }
    private void finishRuns(){
        db.update("""
            UPDATE drive_media_background_runs r SET finished_at=now() WHERE finished_at IS NULL
            AND NOT EXISTS(SELECT 1 FROM drive_media_background_items i WHERE i.run_id=r.id AND i.state IN ('QUEUED','RUNNING'))
            """);
    }
    private void process(Work work){
        // Internal identity comes exclusively from the authenticated, persisted request, never from an API payload.
        // Every service call independently rechecks workspace membership; owner revocation stops the job.
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(work.owner().toString(),null,List.of()));
        SecurityContextHolder.setContext(context);
        String state="FAILED",note="Drive media processing failed; verify access and retry";
        try{
            access.owner(work.workspace());
            if(!media.sourceAuthorized(work.workspace(),work.url())){
                state="WAITING";note=media.workspaceIdentityMode(work.workspace())?"Share this source with the Workspace Google identity; verify Google API access":"Source is outside a verified Workspace folder; share and enroll the folder once";
            }else{
                var plan=media.restore(work.workspace(),new DriveMediaCenterService.Request(work.url(),"",null,false));
                if(!plan.items().stream().allMatch(i->i.publicUrl()!=null)){
                    int cursor=0;
                    while(cursor<plan.items().size()){
                        if(Thread.currentThread().isInterrupted())throw new IllegalStateException("Worker interrupted");
                        access.owner(work.workspace());
                        var result=media.convertSourceBatch(work.workspace(),new DriveMediaCenterService.SourceBatchRequest(work.url(),plan.fingerprint(),cursor,true));
                        if(result.nextCursor()<=cursor||result.nextCursor()>plan.items().size())throw new IllegalStateException("Invalid Drive cursor");
                        cursor=result.nextCursor();
                    }
                    plan=media.restore(work.workspace(),new DriveMediaCenterService.Request(work.url(),"",null,false));
                }
                if(plan.items().isEmpty()||!plan.items().stream().allMatch(i->i.publicUrl()!=null))throw new IllegalStateException("Incomplete media mapping");
                state="READY";note=null;
            }
        }catch(ApiException e){
            if(e.status==HttpStatus.FORBIDDEN){state="WAITING";note="Workspace or Drive permission missing; verify access";}
            else if(e.status==HttpStatus.TOO_MANY_REQUESTS || e.status==HttpStatus.CONFLICT){note="Media busy or source changed; retry after checking";}
            log.info("[DRIVE BACKGROUND] Source not ready: {}",e.status.value());
        }catch(RuntimeException e){log.warn("[DRIVE BACKGROUND] Source failed: {}",e.getClass().getSimpleName());}
        finally{SecurityContextHolder.clearContext();}
        String finalState=state,finalNote=note;
        tx.executeWithoutResult(status->{
            db.update("UPDATE drive_media_background_items SET state=?,note=?,updated_at=now() WHERE run_id=? AND ordinal=? AND state='RUNNING'",finalState,finalNote,work.run(),work.ordinal());
            finishRuns();
        });
    }
}
