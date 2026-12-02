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
    private final AccessService access; private final JdbcTemplate db;
    private final ReentrantLock lock=new ReentrantLock();
    // Cache process-local only. Stable Cloudinary public_id + overwrite=false protects retries across restarts.
    private final Map<String,String> cache=new LinkedHashMap<>(128,.75f,true){protected boolean removeEldestEntry(Map.Entry<String,String> e){return size()>512;}};
    @Value("${app.media.drive-center.enabled:false}") private boolean enabled;
    @Value("${app.media.drive-center.workspace-id:}") private String allowedWorkspace;
    @Value("${app.media.drive-center.allowed-root-ids:}") private String allowedRoots;
    @Value("${app.media.drive-center.max-files:100}") private int maxFiles;
    @Value("${app.media.drive-center.max-entries:1000}") private int maxEntries;
    @Value("${app.media.drive-center.max-depth:10}") private int maxDepth;
    @Value("${app.media.drive-center.max-image-mb:10}") private int maxImage;
    @Value("${app.media.drive-center.max-video-mb:50}") private int maxVideo;
    @Value("${app.media.drive-center.max-total-mb:250}") private int maxTotal;
    public DriveMediaCenterService(GoogleDriveMediaClient drive,CloudinaryStorageService cloudinary,AccessService access,JdbcTemplate db){this.drive=drive;this.cloudinary=cloudinary;this.access=access;this.db=db;}
    public record Request(String first,String second,String fingerprint,boolean confirmUpload){}
    public record RowRequest(String fingerprint,boolean confirmUpload){}
    public record Item(String driveFileId,String name,String type,long size,String revision,String publicUrl,String status){}
    public record Result(boolean preview,String fingerprint,long driveBytes,List<Item> items,List<String> ignored){}
    private record Cells(String first,String second){}
    public Result direct(UUID workspace,Request req,boolean convert) {
        authorize(workspace); if(req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Request required");
        return execute(workspace,new Cells(req.first(),req.second()),req.fingerprint(),req.confirmUpload(),convert);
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
        return execute(workspace,cells.get(0),req.fingerprint(),req.confirmUpload(),convert);
    }
    private void authorize(UUID workspace) {
        access.admin(workspace);
        if(!enabled||!workspace.toString().equals(allowedWorkspace.strip())) throw new ApiException(HttpStatus.FORBIDDEN,"Drive media center is not enabled for this workspace");
    }
    private Result execute(UUID workspace,Cells cells,String expected,boolean confirm,boolean convert) {
        if(convert&&(!confirm||expected==null||!expected.matches("[a-f0-9]{64}"))) throw new ApiException(HttpStatus.BAD_REQUEST,"Preview first and confirm upload with fingerprint");
        if(!lock.tryLock()) throw new ApiException(HttpStatus.CONFLICT,"Drive media center busy");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            Set<String> roots=new HashSet<>();
            for(String root:allowedRoots.split(",")){if(root.isBlank())continue;root=root.strip();if(!DriveMediaPlan.validId(root))throw new IllegalArgumentException("Invalid configured Drive root ID");roots.add(root);}
            var plan=DriveMediaPlan.plan(cells.first(),cells.second(),roots,drive,new DriveMediaPlan.Limits(maxFiles,maxEntries,maxDepth,maxImage*1024L*1024,maxVideo*1024L*1024,maxTotal*1024L*1024));
            if(convert&&!plan.fingerprint().equals(expected)) throw new ApiException(HttpStatus.CONFLICT,"Source media changed; preview again");
            List<Item> items=new ArrayList<>();
            for(var a:plan.assets()) {
                String url=a.publicUrl(); String status=url!=null?"DIRECT":"PLANNED";
                if(convert&&url==null) {
                    String key=DriveMediaPlan.assetKey(workspace,a); url=cache.get(key);
                    if(url!=null) status="REUSED_CACHE";
                    else {
                        byte[] bytes=drive.download(a);
                        url="IMAGE".equals(a.type())?cloudinary.uploadImage(bytes,key):cloudinary.uploadVideo(bytes,key);
                        if(!validUrl(a.type(),url)) throw new IllegalStateException("Cloudinary returned invalid delivery URL");
                        cache.put(key,url); status="READY";
                    }
                }
                items.add(new Item(a.driveId(),a.name(),a.type(),a.size(),a.version(),url,status));
            }
            return new Result(!convert,plan.fingerprint(),plan.bytes(),List.copyOf(items),plan.ignored());
        } catch(ApiException e){throw e;} catch(IllegalArgumentException e){throw new ApiException(HttpStatus.BAD_REQUEST,"Drive media plan rejected: "+e.getMessage());}
          catch(RuntimeException e){
              // Provider errors may include credentials or URLs: do not expose raw exception chains.
              throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive media operation not completed; check Drive access, limits and Cloudinary; retry with fresh preview. Existing uploads are not deleted.");
          } finally {lock.unlock();}
    }
    private static boolean validUrl(String type,String url){return "IMAGE".equals(type)?CloudinaryImageUrl.isDirectImageUrl(url):DriveMediaPlan.videoUrl(url);}
}
