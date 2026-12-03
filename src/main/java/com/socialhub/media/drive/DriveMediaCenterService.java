package com.socialhub.media.drive;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.media.service.implement.CloudinaryImageUrl;
import com.socialhub.media.service.implement.CloudinaryStorageService;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/** Opt-in media pilot. No changes to Posts, post_media, jobs, Sheet or approvals. */
@Service
public class DriveMediaCenterService {
    private final GoogleDriveMediaClient drive; private final CloudinaryStorageService cloudinary;
    private final AccessService access; private final JdbcTemplate db; private final DriveRootRegistry registry; private final DriveOAuthService oauth;
    private final ReentrantLock lock=new ReentrantLock();
    // Cache process-local only. Stable Cloudinary public_id + overwrite=false protects retries across restarts.
    private final Map<String,String> cache=new LinkedHashMap<>(128,.75f,true){protected boolean removeEldestEntry(Map.Entry<String,String> e){return size()>5000;}};
    @Value("${app.media.drive-center.enabled:false}") private boolean enabled;
    @Value("${app.facebook.sheet-run.multi-media-sheet-drive-roots-enabled:false}") private boolean sheetRootsEnabled;
    @Value("${app.media.drive-center.workspace-id:}") private String allowedWorkspace;
    @Value("${app.media.drive-center.allowed-root-ids:}") private String allowedRoots;
    @Value("${app.media.drive-center.additional-workspace-roots:}") private String additionalWorkspaceRoots;
    @Value("${app.media.drive-center.max-files:100}") private int maxFiles;
    @Value("${app.media.drive-center.max-entries:1000}") private int maxEntries;
    @Value("${app.media.drive-center.max-depth:10}") private int maxDepth;
    @Value("${app.media.drive-center.max-image-mb:10}") private int maxImage;
    @Value("${app.media.drive-center.max-video-mb:50}") private int maxVideo;
    @Value("${app.media.drive-center.max-total-mb:250}") private int maxTotal;
    public DriveMediaCenterService(GoogleDriveMediaClient drive,CloudinaryStorageService cloudinary,AccessService access,JdbcTemplate db,DriveRootRegistry registry,DriveOAuthService oauth){this.drive=drive;this.cloudinary=cloudinary;this.access=access;this.db=db;this.registry=registry;this.oauth=oauth;}
    public record Request(String first,String second,String fingerprint,boolean confirmUpload){}
    public record RowRequest(String fingerprint,boolean confirmUpload){}
    public record Item(String driveFileId,String name,String type,long size,String revision,String publicUrl,String status){}
    public record Result(boolean preview,String fingerprint,long driveBytes,List<Item> items,List<String> ignored){}
    public record BatchRequest(String fingerprint,int cursor,boolean confirmUpload){}
    public record BatchResult(String fingerprint,int cursor,int nextCursor,int total,boolean done,List<Item> items){}
    // Workspace-scoped bounded in-memory plans; restart or eviction requires re-preview.
    private final Map<UUID,ScopedPlan> batchPlans=new LinkedHashMap<>(16,.75f,true) {
        protected boolean removeEldestEntry(Map.Entry<UUID,ScopedPlan> e){return size()>16;}
    };
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(DriveMediaCenterService.class);
    private record Cells(String first,String second){}
    private record Scope(UUID generation,GoogleDriveMediaClient client) {boolean delegated(){return generation!=null;}}
    private record ScopedPlan(DriveMediaPlan.Plan plan,UUID generation){}
    private Scope scope(UUID workspace){
        var binding=oauth.binding(workspace);
        if(binding==null){roots(workspace);return new Scope(null,drive);}
        if(!"CONNECTED".equals(binding.status()))throw new ApiException(HttpStatus.FORBIDDEN,"Connect Google Drive before accessing media");
        return new Scope(binding.generation(),drive.withToken(oauth.tokens(workspace,binding.generation())));
    }
    private Set<String> submittedRoots(Cells cells){
        var ids=new HashSet<String>();
        for(String cell:new String[]{cells.first(),cells.second()}){
            if(cell==null)continue;
            if(cell.length()>65536)throw new IllegalArgumentException("Media cell too large");
            for(String raw:cell.split("\\R"))if(!raw.isBlank()){
                var source=DriveMediaPlan.parse(raw.strip());if(source.id()!=null)ids.add(source.id());
                if(ids.size()>maxFiles)throw new IllegalArgumentException("Too many source URLs");
            }
        }
        return Set.copyOf(ids);
    }
    private DriveMediaPlan.Plan bindPlan(DriveMediaPlan.Plan plan,Scope scope){
        if(!scope.delegated())return plan;
        return new DriveMediaPlan.Plan(plan.assets(),plan.ignored(),plan.bytes(),DriveMediaPlan.sha256(plan.fingerprint()+"|"+scope.generation()));
    }
    public Result direct(UUID workspace,Request req,boolean convert) {
        authorize(workspace); if(req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Request required");
        return execute(workspace,new Cells(req.first(),req.second()),req.fingerprint(),req.confirmUpload(),convert,true);
    }
    public Result sheetRow(UUID workspace,UUID connection,int row,RowRequest req,boolean convert) {
        authorize(workspace);
        if(row<2||row>10001||req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Sheet row");
        List<Cells> cells=db.query("""
            SELECT s.image_1,s.image_2 FROM google_sheet_staged_rows s
            JOIN google_sheet_connections c ON c.id=s.connection_id
            WHERE c.id=? AND c.workspace_id=? AND c.sync_status='SYNCED'
              AND s.present_in_sheet AND s.source_row_number=?
            """,(rs,n)->new Cells(rs.getString(1),rs.getString(2)),connection,workspace,row);
        if(cells.size()!=1) throw new ApiException(HttpStatus.NOT_FOUND,"Synced Sheet row not found");
        return execute(workspace,cells.get(0),req.fingerprint(),req.confirmUpload(),convert,true);
    }
    public Result inspect(UUID workspace,Request req) {
        authorize(workspace);
        if(req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Request required");
        return execute(workspace,new Cells(req.first(),req.second()),null,false,false,false);
    }
    private Set<String> roots(UUID workspace) {
        try {
            var configured=DriveWorkspaceRoots.parse(allowedWorkspace,allowedRoots,additionalWorkspaceRoots);
            var roots=DriveRootPolicy.effective(workspace,configured,registry.approved(workspace));
            if(!configured.containsKey(workspace)&&roots.isEmpty()) throw new ApiException(HttpStatus.FORBIDDEN,"Drive media center is not enabled for this workspace");
            return Set.copyOf(roots);
        } catch(IllegalArgumentException e) { throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Invalid Drive workspace configuration"); }
    }
    private void authorize(UUID workspace) {
        access.admin(workspace);
        if(!enabled) throw new ApiException(HttpStatus.FORBIDDEN,"Drive media center is not enabled for this workspace");
    }
    private Result execute(UUID workspace,Cells cells,String expected,boolean confirm,boolean convert,boolean savePlan) {
        if(convert&&(!confirm||expected==null||!expected.matches("[a-f0-9]{64}"))) throw new ApiException(HttpStatus.BAD_REQUEST,"Preview first and confirm upload with fingerprint");
        if(!lock.tryLock()) throw new ApiException(HttpStatus.CONFLICT,"Drive media center busy");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            Scope scope=scope(workspace);
            Set<String> roots=scope.delegated()?submittedRoots(cells):roots(workspace);
            var plan=bindPlan(DriveMediaPlan.plan(cells.first(),cells.second(),roots,scope.client(),new DriveMediaPlan.Limits(maxFiles,maxEntries,maxDepth,maxImage*1024L*1024,maxVideo*1024L*1024,maxTotal*1024L*1024)),scope);
            if(convert&&!plan.fingerprint().equals(expected)) throw new ApiException(HttpStatus.CONFLICT,"Source media changed; preview again");
            if(!convert && savePlan) batchPlans.put(workspace,new ScopedPlan(plan,scope.generation()));
            if(convert && plan.assets().size()>10) throw new ApiException(HttpStatus.BAD_REQUEST,"Use convert-batch for a large plan");
            List<Item> items=new ArrayList<>();
            for(var a:plan.assets()) {
                items.add(toItem(workspace,a,convert,scope));
            }
            return new Result(!convert,plan.fingerprint(),plan.bytes(),List.copyOf(items),plan.ignored());
        } catch(ApiException e){throw e;} catch(IllegalArgumentException e){ log.warn("[DRIVE CENTER] Plan rejected: {}", safeReason(e)); throw new ApiException(HttpStatus.BAD_REQUEST,"Drive media plan rejected: "+e.getMessage());}
          catch(RuntimeException e){
              // Provider errors may include credentials or URLs: do not expose raw exception chains.
              log.warn("[DRIVE CENTER] Operation failed: {}",e.getClass().getSimpleName());
              throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive media operation not completed; check Drive access, limits and Cloudinary; retry with fresh preview. Existing uploads are not deleted.");
          } finally {lock.unlock();}
    }
    public BatchResult convertBatch(UUID workspace,BatchRequest req) {
        authorize(workspace);
        if(req==null||!req.confirmUpload()||req.fingerprint()==null||!req.fingerprint().matches("[a-f0-9]{64}"))
            throw new ApiException(HttpStatus.BAD_REQUEST,"Preview first and confirm upload with fingerprint");
        if(!lock.tryLock()) throw new ApiException(HttpStatus.CONFLICT,"Drive media center busy");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            Scope scope=scope(workspace);
            var saved=batchPlans.get(workspace);
            if(saved==null||!Objects.equals(saved.generation(),scope.generation())||!saved.plan().fingerprint().equals(req.fingerprint()))
                throw new ApiException(HttpStatus.CONFLICT,"Preview missing or changed; preview again");
            var plan=saved.plan();
            int start=req.cursor();
            int end=DriveMediaPlan.batchEnd(plan,start,5,30L*1024*1024);
            // Recheck legacy grants for the entire plan; delegated roots only for the current batch.
            // Every delegated asset is also revalidated before cache return or download.
            Set<String> currentRoots=scope.delegated()?Set.of():roots(workspace);
            var checked=new HashSet<String>();
            for(var asset:scope.delegated()?plan.assets().subList(start,end):plan.assets()) {
                if(asset.driveId()==null)continue;
                var source=DriveMediaPlan.parse(asset.sourceUrl());
                if(scope.delegated()){
                    if(checked.add(source.id())){
                        var root=scope.client().get(source.id(),source.key());
                        if(!source.id().equals(root.id())||root.trashed())throw new ApiException(HttpStatus.FORBIDDEN,"Drive root access changed; preview again");
                    }
                } else if(!currentRoots.contains(source.id()))throw new ApiException(HttpStatus.FORBIDDEN,"Drive root approval changed; preview again");
            }
            List<Item> items=new ArrayList<>();
            for(int i=start;i<end;i++) {
                try { items.add(toItem(workspace,plan.assets().get(i),true,scope)); }
                catch(ApiException e){throw e;} catch(RuntimeException e) {
                    log.warn("[DRIVE CENTER] Batch stopped at cursor={} type={}",i,e.getClass().getSimpleName());
                    // Previous successful files remain cached; repeat same cursor, never skip a failure.
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive media batch failed; retry same cursor after checking provider logs");
                }
            }
            log.info("[DRIVE CENTER] Batch complete {}/{}",end,plan.assets().size());
            return new BatchResult(plan.fingerprint(),start,end,plan.assets().size(),end==plan.assets().size(),List.copyOf(items));
        } catch(ApiException e){throw e;} catch(IllegalArgumentException e) { throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Drive media batch cursor or source"); }
        catch(RuntimeException e){log.warn("[DRIVE CENTER] Batch failed: {}",e.getClass().getSimpleName());throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive media batch failed; check access and retry with fresh preview");}
        finally {lock.unlock();}
    }
    /** Internal entry for the Fanpage preparation ledger. The caller re-resolves a live, authorized Sheet plan. */
    public String convertPreparedAsset(UUID workspace,DriveMediaPlan.Asset asset,Set<String> verifiedSheetRoots) {
        authorize(workspace);
        // Fanpage pilot continues on its explicitly configured legacy workspace only.
        if(oauth.binding(workspace)!=null&&!workspace.toString().equals(allowedWorkspace.strip()))
            throw new ApiException(HttpStatus.FORBIDDEN,"OAuth media is not integrated into Fanpage preparation yet");
        if(asset==null||asset.driveId()==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Drive asset required");
        var root=DriveMediaPlan.parse(asset.sourceUrl());
        if(root.id()==null||(!roots(workspace).contains(root.id()) && !(sheetRootsEnabled && workspace.toString().equals(allowedWorkspace.strip()) && verifiedSheetRoots!=null && verifiedSheetRoots.contains(root.id()))))
            throw new ApiException(HttpStatus.FORBIDDEN,"Drive root not authorized");
        if(!lock.tryLock()) throw new ApiException(HttpStatus.CONFLICT,"Drive media center busy");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            return toItem(workspace,asset,true,new Scope(null,drive)).publicUrl();
        } finally {lock.unlock();}
    }
    private Item toItem(UUID workspace,DriveMediaPlan.Asset a,boolean convert,Scope scope) {
        String url=a.publicUrl(); String status=url!=null?"DIRECT":"PLANNED";
        if(convert&&url==null) {
            // For interactive legacy sessions, admission is checked at operation start. OAuth never falls back.

            if(scope.delegated())scope.client().verifyRevision(a);
            String key=DriveMediaPlan.assetKey(workspace,a); url=cache.get(key);
            if(url!=null) status="REUSED_CACHE";
            else {
                byte[] bytes=scope.client().download(a);
                url="IMAGE".equals(a.type())?cloudinary.uploadImage(bytes,key):cloudinary.uploadVideo(bytes,key);
                if(!validUrl(a.type(),url)) throw new IllegalStateException("Cloudinary returned invalid delivery URL");
                cache.put(key,url); status="READY";
            }
        }
        return new Item(a.driveId(),a.name(),a.type(),a.size(),a.version(),url,status);
    }
    private static String safeReason(IllegalArgumentException e) {
        // Only log a known static category, not untrusted URLs, file names or credentials.
        String reason=Objects.toString(e.getMessage(),"");
        for(String prefix:List.of("Media file count exceeds", "Drive scan exceeds", "Total Drive bytes exceeds", "Total Drive bytes exceed", "Drive file exceeds configured", "Drive file lacks download permission", "Unsupported or unknown Drive media MIME", "Drive shortcuts are not supported", "Invalid Drive media limits", "Drive folder depth exceeds", "No supported media found"))
            if(reason.startsWith(prefix)) return prefix;
        return "invalid input or metadata";
    }
    private static boolean validUrl(String type,String url){return "IMAGE".equals(type)?CloudinaryImageUrl.isDirectImageUrl(url):DriveMediaPlan.videoUrl(url);}
}
