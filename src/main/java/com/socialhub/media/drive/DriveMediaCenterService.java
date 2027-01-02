package com.socialhub.media.drive;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.media.service.implement.CloudinaryImageUrl;
import com.socialhub.media.service.implement.CloudinaryStorageService;
import com.socialhub.media.service.implement.ThreadsVideoNormalizer;
import com.socialhub.media.service.implement.ThreadsVideoProfile;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

/** Authorized media conversion and read-only mapping resolution. Never changes Posts or publishing jobs. */
@Service
public class DriveMediaCenterService {
    /** Exact row-local validation signal; never use this for provider or authorization errors. */
    public static final class UnsupportedMediaMime extends ApiException {
        public UnsupportedMediaMime() {
            super(HttpStatus.BAD_REQUEST,"Drive media plan rejected: Unsupported or unknown Drive media MIME");
        }
    }
    public static final class VideoRejected extends ApiException {
        public final String reason;
        VideoRejected(CompanyThreadsLocalVideo.Reason reason) {
            super(HttpStatus.BAD_REQUEST, reason.name()); this.reason=reason.name();
        }
    }
    /** Authorized media lacks required size/version/checksum; never a permission rejection. */
    public static final class MissingMediaRevision extends ApiException {
        public MissingMediaRevision() {
            super(HttpStatus.BAD_REQUEST,"Drive media lacks size or revision checksum");
        }
    }
    /** Exact size rejection; safe for Company Sheet to defer only this row. */
    public static final class MediaSizeRejected extends ApiException {
        public MediaSizeRejected(String type,long bytes,long limit) {
            super(HttpStatus.BAD_REQUEST,"Drive "+type+" size "+bytes+" exceeds effective limit "+limit+" bytes");
        }
    }
    /** Only upload/format conversion failed after an authorized Drive download.
     * Not emitted for admission, authorization, stale source or mapping failures. */
    public static final class MediaUploadPending extends ApiException {
        public MediaUploadPending() {
            super(HttpStatus.SERVICE_UNAVAILABLE,"Media upload not completed; retry with fresh preview");
        }
    }
    /** Only private image preparation failures; no provider body or URL in diagnostics. */
    public static final class ImagePreparationDeferred extends ApiException {
        public enum Stage { ADMISSION, ORIGINAL_LOOKUP, DOWNLOAD, ORIGINAL_ARCHIVE, ORIGINAL_READ, NORMALIZE, DELIVERY_STORE }
        public enum Reason { IO, WRITER_BUSY, IMAGE_SLOT_BUSY, UNSUPPORTED_INPUT, NO_DECODER, MIME_MISMATCH,
            PIXEL_LIMIT, QUALITY_FLOOR, INVALID_PNG, ANIMATED_PNG, INVALID_JPEG_METADATA, INVALID_EXIF }
        private final Stage stage;
        private final Reason reason;
        public ImagePreparationDeferred(Stage stage,Reason reason){
            super(HttpStatus.SERVICE_UNAVAILABLE,"WAIT_IMAGE_PREPARATION");
            this.stage=Objects.requireNonNull(stage);this.reason=Objects.requireNonNull(reason);
        }
        public Stage stage(){return stage;}
        public Reason reason(){return reason;}
        public boolean rejected(){return reason!=Reason.IO && reason!=Reason.WRITER_BUSY && reason!=Reason.IMAGE_SLOT_BUSY;}
        public String state(){return rejected()?"WAIT_ORDER_HEAD_IMAGE_REJECTED":(reason==Reason.WRITER_BUSY||reason==Reason.IMAGE_SLOT_BUSY)
                ?"WAIT_ORDER_HEAD_IMAGE_BUSY":"WAIT_ORDER_HEAD_IMAGE_IO";}
        public int retrySeconds(){return rejected()?900:(reason==Reason.WRITER_BUSY||reason==Reason.IMAGE_SLOT_BUSY)?60:120;}
    }
    /** A complete, checksum-matching file does not match the declared standard media MIME. */
    public static final class MediaSignatureRejected extends ApiException {
        public MediaSignatureRejected(){super(HttpStatus.BAD_REQUEST,"Drive media signature does not match MIME");}
    }
    /** Only a typed, row-local revision or byte transport failure (not access/admission/mapping). */
    public static final class MediaReadPending extends ApiException {
        private final DriveMediaRetryReason reason;
        public MediaReadPending(DriveMediaRetryReason reason) {
            super(HttpStatus.SERVICE_UNAVAILABLE,"Drive media retry: "+reason.name());
            this.reason=reason;
        }
        public DriveMediaRetryReason reason(){return reason;}
    }
    /** Local, asset-specific failure; no grant, quota or generic provider failure is represented here.
     * Safe to defer only that unbound draft row. It does not prove invalidity or permit publication. */
    public static final class LocalVideoDeferred extends ApiException {
        public enum Reason {
            INPUT_SIZE_CHANGED, INPUT_CHECKSUM_CHANGED, INPUT_SIGNATURE_MISMATCH,
            INPUT_PROBE, ENCODE, OUTPUT_PROBE, OUTPUT_VERIFY
        }
        private final Reason reason;
        public LocalVideoDeferred(Reason reason) {
            super(HttpStatus.SERVICE_UNAVAILABLE,"WAIT_VIDEO_NORMALIZATION");
            this.reason=Objects.requireNonNull(reason);
        }
        public Reason reason(){return reason;}
    }
    /** Local contention only; never classify an upstream HTTP 429 as this. */
    public static final class MediaAdmissionBusy extends ApiException {
        public MediaAdmissionBusy(String message) { super(HttpStatus.TOO_MANY_REQUESTS,message); }
    }
    private com.socialhub.media.selfhost.SelfHostedMedia selfHosted;
    @org.springframework.beans.factory.annotation.Autowired
    void selfHosted(com.socialhub.media.selfhost.SelfHostedMedia media){this.selfHosted=media;}
    @Value("${app.media.drive-center.company-self-hosted-shared-admission:true}")
    private boolean sharedCompanyAdmission=true;
    private boolean companyShared(boolean threads){return sharedCompanyAdmission && selfHostedWrite(threads);}
    private boolean selfHostedWrite(boolean companyThreads) {
        if(!companyThreads || selfHosted==null || !selfHosted.writes())return false;
        if(!localVideoEnabled || !persistentMappingEnabled)throw new IllegalStateException("Self-hosted requires local video and persistent mapping");
        return true;
    }
    public boolean validLocalVideoReceipt(UUID workspace,String key,String url){
        return (selfHosted!=null && selfHosted.valid(workspace,key,"VIDEO",url)) || videoNormalizer.localReceipt(key,url);
    }
    private final GoogleDriveMediaClient drive; private final CloudinaryStorageService cloudinary;
    private final AccessService access; private final JdbcTemplate db; private final DriveRootRegistry registry;
    private final WorkspaceGoogleIdentityService identities;
    private final ThreadsVideoNormalizer videoNormalizer;
    // Exclusive generic operations; opt-in bounded stateless self-hosted Company Threads lanes.
    private final DriveMediaAdmission admission=new DriveMediaAdmission(3,2);
    private DriveMediaAdmission.Lease admit(UUID workspace,boolean upload) {
        return admit(workspace,upload,false);
    }
    private DriveMediaAdmission.Lease admit(UUID workspace,boolean upload,boolean companyShared) {
        var slot=admission.tryEnter(workspace,upload,companyShared);
        if(slot==null) throw new MediaAdmissionBusy("Drive media center busy; retry later");
        return slot;
    }
    // Cache process-local only. Stable Cloudinary public_id + overwrite=false protects retries across restarts.
    private final Map<String,String> cache=Collections.synchronizedMap(new LinkedHashMap<>(128,.75f,true){protected boolean removeEldestEntry(Map.Entry<String,String> e){return size()>5000;}});
    @Value("${app.media.drive-center.persistent-mapping-enabled:false}") private boolean persistentMappingEnabled;
    @Value("${app.media.drive-center.persistent-threads-import-enabled:false}") private boolean persistentThreadsImportEnabled;
    @Value("${app.media.drive-center.enabled:false}") private boolean enabled;
    @Value("${app.media.drive-center.max-files:100}") private int maxFiles;
    @Value("${app.media.drive-center.max-entries:1000}") private int maxEntries;
    @Value("${app.media.drive-center.max-depth:10}") private int maxDepth;
    @Value("${app.media.drive-center.max-image-mb:10}") private int maxImage;
    @Value("${app.media.drive-center.max-video-mb:50}") private int maxVideo;
    @Value("${app.media.drive-center.max-total-mb:250}") private int maxTotal;
    // Company Threads uses bounded disk streaming above 95 MiB; other paths retain legacy limits.
    @Value("${app.media.drive-center.company-transfer-video-mb:954}") private int companyTransferVideoMb;
    @Value("${app.media.drive-center.threads-local-video-enabled:false}") private boolean localVideoEnabled;
    @Value("${app.media.drive-center.threads-local-video-input-mib:2048}") private int localVideoInputMiB;
    private int localVideoEncodeTimeoutSeconds=CompanyThreadsLocalVideo.MAX_ENCODE_TIMEOUT_SECONDS;
    @Value("${app.media.drive-center.threads-local-video-encode-timeout-seconds:360}")
    void localVideoEncodeTimeoutSeconds(int seconds){
        CompanyThreadsLocalVideo.encodeTimeout(seconds); // reject invalid configuration at startup
        localVideoEncodeTimeoutSeconds=seconds;
    }
    private int archivedVideoEncodeTimeoutSeconds=CompanyThreadsLocalVideo.MAX_ARCHIVED_ENCODE_TIMEOUT_SECONDS;
    @Value("${app.media.drive-center.threads-archived-video-encode-timeout-seconds:600}")
    void archivedVideoEncodeTimeoutSeconds(int seconds){
        if(seconds<60 || seconds>CompanyThreadsLocalVideo.MAX_ARCHIVED_ENCODE_TIMEOUT_SECONDS)
            throw new IllegalArgumentException("Archived video encode timeout must be 60..600 seconds");
        archivedVideoEncodeTimeoutSeconds=seconds;
    }
    @Value("${app.facebook.graph-version:v23.0}") private String facebookGraphVersion;
    private DriveMediaPlan.Limits companyLimits(String platform) {
        if(localVideoEnabled && "THREADS".equals(platform)){
            boolean privateStorage=selfHostedWrite(true);
            var bounds=CompanyMediaSizePolicy.localThreads(localVideoInputMiB,limits(),privateStorage);
            if(privateStorage) return new DriveMediaPlan.Limits(bounds.maxFiles(),bounds.maxEntries(),bounds.maxDepth(),
                    Math.min(bounds.maxImage(),selfHosted.originalMaxBytes()),
                    Math.min(bounds.maxVideo(),selfHosted.originalMaxBytes()),bounds.maxTotal());
            return bounds;
        }
        return CompanyMediaSizePolicy.resolve(platform,facebookGraphVersion,companyTransferVideoMb,limits());
    }
    public DriveMediaCenterService(GoogleDriveMediaClient drive,CloudinaryStorageService cloudinary,AccessService access,JdbcTemplate db,DriveRootRegistry registry,WorkspaceGoogleIdentityService identities,ThreadsVideoNormalizer videoNormalizer){this.drive=drive;this.cloudinary=cloudinary;this.access=access;this.db=db;this.registry=registry;this.identities=identities;this.videoNormalizer=videoNormalizer;}
    private GoogleDriveMediaClient client(UUID workspace){
        return identities.workspaceIdentityEnabled(workspace)?drive.withWorkspaceToken(()->identities.workspaceDriveToken(workspace)):drive;
    }
    boolean workspaceIdentityMode(UUID workspace){return identities.workspaceIdentityEnabled(workspace);}
    private boolean readable(GoogleDriveMediaClient client,String id,String key){
        var info=client.get(id,key);
        return id.equals(info.id())&&!info.trashed()&&!"application/vnd.google-apps.shortcut".equals(info.mime())&&(DriveMediaPlan.FOLDER.equals(info.mime())||info.downloadable());
    }
    public record Request(String first,String second,String fingerprint,boolean confirmUpload){}
    public record RowRequest(String fingerprint,boolean confirmUpload){}
    public record Item(String driveFileId,String name,String type,long size,String revision,String publicUrl,String status){}
    public record Result(boolean preview,String fingerprint,long driveBytes,List<Item> items,List<String> ignored){}
    public record BatchRequest(String fingerprint,int cursor,boolean confirmUpload){}
    public record SourceBatchRequest(String first,String fingerprint,int cursor,boolean confirmUpload){}
    public record BatchResult(String fingerprint,int cursor,int nextCursor,int total,boolean done,List<Item> items){}
    // Workspace-scoped bounded in-memory plans; restart or eviction requires re-preview.
    private final Map<UUID,SavedPlan> batchPlans=Collections.synchronizedMap(new LinkedHashMap<>(16,.75f,true) {
        protected boolean removeEldestEntry(Map.Entry<UUID,SavedPlan> e){return size()>16;}
    });
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(DriveMediaCenterService.class);
    private record Cells(String first,String second){}
    private record SavedPlan(DriveMediaPlan.Plan plan,Cells cells){}
    private DriveMediaPlan.Limits limits(){
        if(maxImage>10) throw new IllegalArgumentException("Legacy Drive image transport limit exceeded");
        if(maxVideo>95) throw new IllegalArgumentException("Legacy Drive video transport limit exceeded");
        if(maxVideo>2048||maxTotal>4096)throw new IllegalArgumentException("Invalid legacy Drive media limits");
        return new DriveMediaPlan.Limits(maxFiles,maxEntries,maxDepth,maxImage*1048576L,maxVideo*1048576L,maxTotal*1048576L);
    }
    private DriveMediaPlan.Plan plan(UUID workspace,Cells cells){
        return scopedPlan(workspace,cells,limits());
    }
    /** Dedicated folder grants are inherited only after live ancestry verification. */
    private Set<String> authorizedRoots(UUID workspace,DriveRootRegistry.Grants grants,Cells cells){
        Set<String> authorized=new HashSet<>();
        for(String cell:new String[]{cells.first(),cells.second()}) if(cell!=null){
            if(cell.length()>65536)throw new IllegalArgumentException("Media cell too large");
            for(String raw:cell.split("\\R")) if(!raw.isBlank()){
                var src=DriveMediaPlan.parse(raw.strip());
                if(src.id()!=null){
                    if(!(workspaceIdentityMode(workspace)?readable(client(workspace),src.id(),src.key()):DriveFolderGrant.allowed(src.id(),src.key(),grants.allowed(),grants.denied(),client(workspace)::lineage)))
                        throw new ApiException(HttpStatus.FORBIDDEN,"Drive source is outside the verified Workspace folder");
                    authorized.add(src.id());
                }
            }
        }
        return Set.copyOf(authorized);
    }
    private DriveMediaPlan.Plan scopedPlan(UUID workspace,Cells cells,DriveMediaPlan.Limits bounds){
        var grants=workspaceIdentityMode(workspace)?new DriveRootRegistry.Grants(Set.of(),Set.of()):registry.grants(workspace);
        Set<String> authorized=authorizedRoots(workspace,grants,cells);
        var scopedClient=client(workspace);
        // Never walk a child explicitly reserved/revoked even inside an otherwise authorized folder.
        DriveMediaPlan.Drive scoped=new DriveMediaPlan.Drive(){
            public DriveMediaPlan.FileInfo get(String id,String key){
                if(grants.denied().contains(id))throw new ApiException(HttpStatus.FORBIDDEN,"Drive source reserved or revoked");
                return scopedClient.get(id,key);
            }
            public List<DriveMediaPlan.FileInfo> children(DriveMediaPlan.FileInfo folder){
                var children=scopedClient.children(folder);
                if(children.stream().anyMatch(child->grants.denied().contains(child.id())))
                    throw new ApiException(HttpStatus.FORBIDDEN,"Drive folder contains a reserved or revoked source");
                return children;
            }
        };
        return DriveMediaPlan.plan(cells.first(),cells.second(),authorized,scoped,bounds);
    }
    /** Recheck immediately before returning a mapping or uploading bytes (moves/revokes fail closed). */
    private void verifyAssetGrant(UUID workspace,DriveMediaPlan.Asset asset){
        if(asset.driveId()==null)return;
        var src=DriveMediaPlan.parse(asset.sourceUrl());
        if(workspaceIdentityMode(workspace)){
            var c=client(workspace);
            if(!readable(c,src.id(),src.key())||!readable(c,asset.driveId(),asset.resourceKey())||
               !DriveFolderGrant.memberOf(asset.driveId(),asset.resourceKey(),src.id(),Set.of(),c::lineage))
                throw new ApiException(HttpStatus.FORBIDDEN,"Workspace Google identity cannot verify media source or ancestry");
            return;
        }
        var grants=registry.grants(workspace);
        if(!DriveFolderGrant.allowed(src.id(),src.key(),grants.allowed(),grants.denied(),client(workspace)::lineage)
            || !DriveFolderGrant.memberOf(asset.driveId(),asset.resourceKey(),src.id(),grants.denied(),client(workspace)::lineage))
            throw new ApiException(HttpStatus.FORBIDDEN,"Drive source permission changed");
    }
    /** Called only by the authenticated request/worker; no URL is an approval. */
    public boolean sourceAuthorized(UUID workspace,String url){
        authorize(workspace);
        var src=DriveMediaPlan.parse(url);
        if(src.id()==null)throw new IllegalArgumentException("Drive URL required");
        if(workspaceIdentityMode(workspace)){
            try{return readable(client(workspace),src.id(),src.key());}
            catch(ApiException e){if(e.status==HttpStatus.FORBIDDEN)return false;throw e;}
        }
        var grants=registry.grants(workspace);
        return DriveFolderGrant.allowed(src.id(),src.key(),grants.allowed(),grants.denied(),client(workspace)::lineage);
    }
    /** Verify workspace approval without treating a submitted URL as authorization. */
    public void requireApprovedSources(UUID workspace,String first,String second){
        authorize(workspace);
        authorizedRoots(workspace,workspaceIdentityMode(workspace)?new DriveRootRegistry.Grants(Set.of(),Set.of()):registry.grants(workspace),new Cells(first,second));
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
    /** Read-only lookup; never replaces a batch plan or uploads media. */
    public Result restore(UUID workspace,Request req) {
        authorize(workspace);
        if(req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Request required");
        if(!persistentMappingEnabled)throw new ApiException(HttpStatus.FORBIDDEN,"Persistent Drive mapping not enabled");
        return execute(workspace,new Cells(req.first(),req.second()),null,false,false,false,true);
    }
    public Result restoreCompanyMedia(UUID workspace,Request req,String platform) {
        authorize(workspace);
        if(req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Request required");
        if(!persistentMappingEnabled)throw new ApiException(HttpStatus.FORBIDDEN,"Persistent Drive mapping not enabled");
        return execute(workspace,new Cells(req.first(),req.second()),null,false,false,false,true,companyLimits(platform),companyShared("THREADS".equals(platform)));
    }
    public Result convertCompanyMedia(UUID workspace,Request req,String platform) {
        authorize(workspace);
        if(req==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Request required");
        return execute(workspace,new Cells(req.first(),req.second()),req.fingerprint(),req.confirmUpload(),true,false,false,companyLimits(platform),companyShared("THREADS".equals(platform)));
    }
    public record RestoreStatus(String state,Result plan,String note) {}
    /** One source, read-only; missing source permission is a normal result. Role denial stays 403. */
    public RestoreStatus restoreStatus(UUID workspace,Request req) {
        authorize(workspace);
        if(!persistentMappingEnabled)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Persistent Drive mapping not enabled");
        if(req==null||req.first()==null||req.first().length()>2048||req.first().contains("\n")||req.first().contains("\r")||(req.second()!=null&&!req.second().isBlank()))
            throw new ApiException(HttpStatus.BAD_REQUEST,"One Drive source required");
        try { if(DriveMediaPlan.parse(req.first().strip()).id()==null)throw new IllegalArgumentException(); }
        catch(IllegalArgumentException e){throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Drive source URL");}
        try {
            var restored=execute(workspace,new Cells(req.first(),""),null,false,false,false,true);
            boolean ready=!restored.items().isEmpty() && restored.items().stream().allMatch(i->i.publicUrl()!=null);
            return new RestoreStatus(ready?"READY":"MISSING",ready?restored:null,ready?null:"Media mapping not yet available");
        } catch(ApiException e) {
            if(e.status!=HttpStatus.FORBIDDEN)throw e;
            return new RestoreStatus("WAITING",null,"Source is outside a verified Workspace grant or access was revoked");
        }
    }
    /** Opt-in for service-account mappings; source approval is rechecked for every row. */
    private boolean mappedThreadsImport(UUID workspace){
        if(!enabled||!persistentMappingEnabled||!persistentThreadsImportEnabled)return false;
        authorize(workspace);
        return true;
    }
    public static boolean containsDrive(String first,String second){
        for(String cell:new String[]{first,second}) if(cell!=null) for(String raw:cell.split("\\R")) {
            try {var host=java.net.URI.create(raw.strip()).getHost();if("drive.google.com".equalsIgnoreCase(host)||"www.drive.google.com".equalsIgnoreCase(host))return true;}
            catch(IllegalArgumentException ignored) { }
        }
        return false;
    }
    // Direct Sheet preview scans physical rows 2..2000 (header is row 1).
    public static final int MAX_DIRECT_SHEET_ROWS = 1999;
    private static final int MAX_THREADS_MEDIA_PER_POST = 20;
    public ThreadsImportSession beginThreadsImport(UUID workspace){
        return mappedThreadsImport(workspace)?new ThreadsImportSession(workspace,200,400):null;
    }
    /** Called by the server-side confirmed Direct Sheet import only. The row count
        is derived from the re-read and fingerprint-checked plan, not from client input. */
    public ThreadsImportSession beginThreadsSheetImport(UUID workspace,int confirmedRows){
        if(confirmedRows<1 || confirmedRows>MAX_DIRECT_SHEET_ROWS)
            throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid confirmed Direct Sheet row count");
        int budget=Math.multiplyExact(confirmedRows,MAX_THREADS_MEDIA_PER_POST);
        return mappedThreadsImport(workspace)?new ThreadsImportSession(workspace,budget,budget):null;
    }
    /** Request-local supplier; never stored in a service field or shared between owners. */
    public final class ThreadsImportSession {
        private final UUID workspace;
        private final int maxSources,maxAssets;
        private int sources,assets;
        // Exact source URL, same workspace, same authenticated import only.
        // Short reuse window bounds stale Drive metadata; a new import starts empty.
        private final Map<String, VerifiedImportSource> sourcePlans = new LinkedHashMap<>(128,.75f,true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String,VerifiedImportSource> entry) {
                return size()>200;
            }
        };
        private ThreadsImportSession(UUID workspace,int maxSources,int maxAssets){
            this.workspace=workspace;this.maxSources=maxSources;this.maxAssets=maxAssets;
        }
        private VerifiedImportSource sourcePlan(String source,String companyPlatform) {
            long now = System.nanoTime();
            String cacheKey=Objects.toString(companyPlatform,"")+"\n"+source;
            var cached = sourcePlans.get(cacheKey);
            if (cached != null && now - cached.checkedAtNanos() < IMPORT_REUSE_NANOS)
                return cached;
            var bounds=companyLimits(companyPlatform);
            var plan = scopedPlan(workspace, new Cells(source, ""),
                    new DriveMediaPlan.Limits(Math.min(bounds.maxFiles(),20),bounds.maxEntries(),bounds.maxDepth(),
                            bounds.maxImage(),bounds.maxVideo(),bounds.maxTotal()));
            var fresh = new VerifiedImportSource(plan, now, new HashMap<>());
            sourcePlans.put(cacheKey, fresh);
            return fresh;
        }
        public List<DriveThreadsImportRules.Asset> resolve(String first,String second,String type){
            return resolve(first,second,type,false);
        }
        public List<DriveThreadsImportRules.Asset> resolve(String first,String second,String type,boolean companyThreads){
            return resolveThreadsImport(this,first,second,type,companyThreads,companyThreads?"THREADS":null);
        }
        public List<DriveThreadsImportRules.Asset> resolveCompany(String first,String second,String type,String platform) {
            return resolveThreadsImport(this,first,second,type,"THREADS".equals(platform),platform);
        }
    }
    private static final long IMPORT_REUSE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    private record VerifiedImportSource(DriveMediaPlan.Plan plan, long checkedAtNanos,
                                        Map<String,String> verifiedUrls) {}

    /** Resolve each original D/E source in order. All files must have a verified receipt.
        No downloads/uploads, no batch mutation. Folder expansion is bounded by the existing Threads limit. */
    private List<DriveThreadsImportRules.Asset> resolveThreadsImport(ThreadsImportSession session,String first,String second,String explicitType,boolean companyThreads,String companyPlatform){
        UUID workspace=session.workspace;
        if(!mappedThreadsImport(workspace))throw new ApiException(HttpStatus.FORBIDDEN,"Mapped Threads import disabled");
        var slot=admit(workspace,false,companyShared(companyThreads));
        try(slot;var lease=MaintenanceGate.tryEnter()) {
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            List<DriveThreadsImportRules.Asset> out=new ArrayList<>(); Set<String> unique=new HashSet<>(); int ordinal=0; long totalBytes=0;
            for(String cell:new String[]{first,second}) if(cell!=null){
                if(cell.length()>65536)throw new IllegalArgumentException("Media cell too large");
                for(String raw:cell.split("\\R")){
                    if(raw.isBlank())continue;
                    String source=raw.strip();
                    // Both request-wide and per-post budgets remain enforced.
                    if(++ordinal>MAX_THREADS_MEDIA_PER_POST)throw new IllegalArgumentException("Threads supports at most 20 media sources");
                    if(++session.sources>session.maxSources){
                        log.warn("[DRIVE IMPORT] Source budget exceeded: workspace={} sources={} limit={}",workspace,session.sources,session.maxSources);
                        throw new ApiException(HttpStatus.BAD_REQUEST,"Mapped Threads import source budget exceeded; transaction not imported");
                    }
                    var resolvedSource = session.sourcePlan(source,companyPlatform);
                    var plan = resolvedSource.plan();
                    if(!plan.ignored().isEmpty())throw new IllegalArgumentException("Folder contains unsupported entries; review before import");
                    totalBytes=Math.addExact(totalBytes,plan.bytes());
                    if(totalBytes>companyLimits(companyPlatform).maxTotal())throw new IllegalArgumentException("Total media bytes exceed configured limit");
                    for(var a:plan.assets()){
                        if(out.size()>=MAX_THREADS_MEDIA_PER_POST)throw new IllegalArgumentException("Threads supports at most 20 media");
                        if(++session.assets>session.maxAssets){
                            log.warn("[DRIVE IMPORT] Asset budget exceeded: workspace={} assets={} limit={}",workspace,session.assets,session.maxAssets);
                            throw new ApiException(HttpStatus.BAD_REQUEST,"Mapped Threads import asset budget exceeded; transaction not imported");
                        }
                        String key=a.driveId()==null?null:mediaKey(workspace,a,companyThreads);
                        if(!unique.add(key==null?"url:"+a.publicUrl():key))throw new IllegalArgumentException("Duplicate media in one Threads post");
                        String url;
                        if (key == null) {
                            url = a.publicUrl();
                        } else {
                            // Only reuse successful lookups from a recent verification of this exact source.
                            // Do not share cache across workspaces, users, imports or source aliases.
                            var verified = resolvedSource.verifiedUrls();
                            boolean recent = System.nanoTime() - resolvedSource.checkedAtNanos() < IMPORT_REUSE_NANOS;
                            url = recent ? verified.get(key) : null;
                            if (url == null) {
                                url = lookupMapping(workspace, a, companyThreads);
                                if (url != null && recent) verified.put(key, url);
                            }
                        }
                        if(url==null)throw new ApiException(HttpStatus.CONFLICT,"Convert all Drive media in Preview before importing Threads");
                        out.add(new DriveThreadsImportRules.Asset(source,url,a.type(),key,ordinal));
                    }
                }
            }
            return DriveThreadsImportRules.validate(out,explicitType,companyThreads);
        }catch(ApiException e){throw e;}catch(IllegalArgumentException e){throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Threads media: "+e.getMessage());}
        catch(RuntimeException e){log.warn("[DRIVE IMPORT] Resolution failed: {}",e.getClass().getSimpleName());throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Could not verify current Drive mapping; preview again before import");}
    }
    private void authorize(UUID workspace) {
        access.admin(workspace);
        if(!enabled) throw new ApiException(HttpStatus.FORBIDDEN,"Drive media center is not enabled for this workspace");
    }
    private Result execute(UUID workspace,Cells cells,String expected,boolean confirm,boolean convert,boolean savePlan) {
        return execute(workspace,cells,expected,confirm,convert,savePlan,false);
    }
    private Result execute(UUID workspace,Cells cells,String expected,boolean confirm,boolean convert,boolean savePlan,boolean restore) {
        return execute(workspace,cells,expected,confirm,convert,savePlan,restore,limits(),false);
    }
    private Result execute(UUID workspace,Cells cells,String expected,boolean confirm,boolean convert,boolean savePlan,boolean restore,DriveMediaPlan.Limits bounds,boolean companyShared) {
        if(convert&&(!confirm||expected==null||!expected.matches("[a-f0-9]{64}"))) throw new ApiException(HttpStatus.BAD_REQUEST,"Preview first and confirm upload with fingerprint");
        var slot=admit(workspace,convert,companyShared);
        try(slot;var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            var plan=scopedPlan(workspace,cells,bounds);
            if(convert&&!plan.fingerprint().equals(expected)) throw new ApiException(HttpStatus.CONFLICT,"Source media changed; preview again");
            if(!convert && savePlan) batchPlans.put(workspace,new SavedPlan(plan,cells));
            if(convert && plan.assets().size()>10) throw new ApiException(HttpStatus.BAD_REQUEST,"Use convert-batch for a large plan");
            List<Item> items=new ArrayList<>();
            for(var a:plan.assets()) {
                if(restore && persistentMappingEnabled && a.driveId()!=null){
                    String mapped=lookupMapping(workspace,a,bounds.maxImage()>CompanyMediaSizePolicy.TRANSPORT_IMAGE_MAX);
                    items.add(new Item(a.driveId(),a.name(),a.type(),a.size(),a.version(),mapped,mapped==null?"PLANNED":"REUSED_CACHE"));
                }else items.add(toItem(workspace,a,convert,bounds.maxImage()>CompanyMediaSizePolicy.TRANSPORT_IMAGE_MAX));
            }
            return new Result(!convert,plan.fingerprint(),plan.bytes(),List.copyOf(items),plan.ignored());
         } catch(DriveMediaPlan.MediaSignatureException e) {
            log.warn("[DRIVE CENTER] Media rejected reason=MEDIA_SIGNATURE_MISMATCH");
            throw new MediaSignatureRejected();
         } catch(DriveMediaPlan.AssetRetryException e) {
            if(Thread.currentThread().isInterrupted()) throw e;
            log.warn("[DRIVE CENTER] Media read deferred reason={}",e.reason);
            throw new MediaReadPending(e.reason);
         } catch(DriveMediaPlan.MediaSizeException e) {
            log.warn("[DRIVE CENTER] File size rejected type={} bytes={} limit={}",e.type,e.bytes,e.limit);
            throw new MediaSizeRejected(e.type,e.bytes,e.limit);
        } catch(DriveMediaPlan.MissingRevisionMetadata e) {
            log.warn("[DRIVE CENTER] Plan rejected reason=MEDIA_REVISION_METADATA_MISSING");
            throw new MissingMediaRevision();
        } catch(DriveMediaPlan.UnsupportedMimeException e) {
            log.warn("[DRIVE CENTER] Plan rejected: Unsupported or unknown Drive media MIME");
            throw new UnsupportedMediaMime();
        } catch(ApiException e){throw e;} catch(IllegalArgumentException e){ log.warn("[DRIVE CENTER] Plan rejected: {} origin={}", safeReason(e), e.getStackTrace().length==0?"unknown":e.getStackTrace()[0]); throw new ApiException(HttpStatus.BAD_REQUEST,"Drive media plan rejected: "+e.getMessage());}
          catch(RuntimeException e){
              // Provider errors may include credentials or URLs: do not expose raw exception chains.
              log.warn("[DRIVE CENTER] Operation failed: {} reason={}",e.getClass().getSimpleName(),safeOperationReason(e));
              throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive media operation not completed; check Drive access, limits and Cloudinary; retry with fresh preview. Existing uploads are not deleted.");
          }
    }
    public BatchResult convertBatch(UUID workspace,BatchRequest req) {
        authorize(workspace);
        if(req==null||!req.confirmUpload()||req.fingerprint()==null||!req.fingerprint().matches("[a-f0-9]{64}"))
            throw new ApiException(HttpStatus.BAD_REQUEST,"Preview first and confirm upload with fingerprint");
        var slot=admit(workspace,true);
        try(slot;var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            var saved=batchPlans.get(workspace);
            if(saved==null||!saved.plan().fingerprint().equals(req.fingerprint()))
                throw new ApiException(HttpStatus.CONFLICT,"Preview missing or changed; preview again");
            // Re-resolve the bounded source plan using current workspace grants and live metadata.
            // This also detects files moved out of approved folders before a later batch.
            var plan=plan(workspace,saved.cells());
            if(!plan.fingerprint().equals(saved.plan().fingerprint()))
                throw new ApiException(HttpStatus.CONFLICT,"Drive source or approval changed; preview again");
            int start=req.cursor();
            int end=DriveMediaPlan.batchEnd(plan,start,5,30L*1024*1024);
            List<Item> items=new ArrayList<>();
            for(int i=start;i<end;i++) {
                try { items.add(toItem(workspace,plan.assets().get(i),true)); }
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
    }
    /** Stateless source batches do not overwrite a separate Media Center batch plan. */
    public BatchResult convertSourceBatch(UUID workspace,SourceBatchRequest req) {
        authorize(workspace);
        if(req==null||!req.confirmUpload()||req.first()==null||req.first().length()>2048||req.first().contains("\n")||req.first().contains("\r")||req.fingerprint()==null||!req.fingerprint().matches("[a-f0-9]{64}"))
            throw new ApiException(HttpStatus.BAD_REQUEST,"One source and confirmed fingerprint required");
        var slot=admit(workspace,true);
        try(slot;var lease=MaintenanceGate.tryEnter()) {
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            var current=plan(workspace,new Cells(req.first(),""));
            if(!current.fingerprint().equals(req.fingerprint()))throw new ApiException(HttpStatus.CONFLICT,"Drive source or approval changed; preview again");
            int start=req.cursor(), end=DriveMediaPlan.batchEnd(current,start,5,30L*1024*1024);
            List<Item> items=new ArrayList<>();
            for(int i=start;i<end;i++)items.add(toItem(workspace,current.assets().get(i),true));
            return new BatchResult(current.fingerprint(),start,end,current.assets().size(),end==current.assets().size(),List.copyOf(items));
        }catch(ApiException e){throw e;}
        catch(IllegalArgumentException e){throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid or unauthorized Drive source or batch cursor");}
        catch(RuntimeException e){log.warn("[DRIVE SOURCE BATCH] Failed: {}",e.getClass().getSimpleName());throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive source batch failed; check permissions and retry");}
    }
    /** Metadata-only plan for the Fanpage ledger. Same authorization as interactive media. */
    public DriveMediaPlan.Plan planForFanpage(UUID workspace,String first,String second) {
        access.admin(workspace);
        if(containsDrive(first,second))authorize(workspace);
        var slot=admit(workspace,false);
        try(slot;var lease=MaintenanceGate.tryEnter()) {
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            if(!containsDrive(first,second))return DriveMediaPlan.plan(first,second,Set.of(),client(workspace),limits());
            return plan(workspace,new Cells(first,second));
        }
    }
    /** Verify even cached Fanpage receipts; a Sheet link is never an authorization. */
    public void verifyPreparedAsset(UUID workspace,DriveMediaPlan.Asset asset) {
        authorize(workspace);
        if(asset==null||asset.driveId()==null||asset.size()>CompanyMediaSizePolicy.TRANSPORT_VIDEO_MAX)throw new ApiException(HttpStatus.BAD_REQUEST,"Drive asset required within legacy transfer limit");
        verifyAssetGrant(workspace,asset);
        client(workspace).verifyRevision(asset);
    }
    public String convertPreparedAsset(UUID workspace,DriveMediaPlan.Asset asset,Set<String> verifiedSheetRoots) {
        authorize(workspace);
        if(asset==null||asset.driveId()==null||asset.size()>CompanyMediaSizePolicy.TRANSPORT_VIDEO_MAX)throw new ApiException(HttpStatus.BAD_REQUEST,"Drive asset required within legacy transfer limit");
        var src=DriveMediaPlan.parse(asset.sourceUrl());
        if(src.id()==null||verifiedSheetRoots==null||!verifiedSheetRoots.contains(src.id()))throw new ApiException(HttpStatus.FORBIDDEN,"Source does not match verified Sheet row");
        var slot=admit(workspace,true);
        try(slot;var lease=MaintenanceGate.tryEnter()) {
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            return toItem(workspace,asset,true).publicUrl();
        }
    }
    private DrivePersistentMapping.Store mappingStore(){
        return new DrivePersistentMapping.Store(){
            public String find(UUID w,String k){
                var rows=db.query("SELECT public_url FROM drive_persistent_media_mapping WHERE workspace_id=? AND asset_key=?",(rs,n)->rs.getString(1),w,k);
                return rows.isEmpty()?null:rows.getFirst();
            }
            public void save(UUID w,String k,String u){
                db.update("INSERT INTO drive_persistent_media_mapping(workspace_id,asset_key,public_url) VALUES (?,?,?) ON CONFLICT (workspace_id,asset_key) DO NOTHING",w,k,u);
            }
        };
    }
    private static boolean optimizeImage(DriveMediaPlan.Asset a, boolean companyThreads) {
        return companyThreads && "IMAGE".equals(a.type()) && a.size()>CompanyMediaSizePolicy.THREADS_IMAGE_MAX;
    }
    private static boolean optimizeVideo(DriveMediaPlan.Asset a, boolean companyThreads) {
        return companyThreads && "VIDEO".equals(a.type()) && a.driveId()!=null;
    }
    private String mediaKey(UUID workspace,DriveMediaPlan.Asset a,boolean companyThreads) {
        String key=DriveMediaPlan.assetKey(workspace,a);
        if(selfHostedWrite(companyThreads)) {
            String variant=optimizeVideo(a,companyThreads)?ThreadsVideoProfile.localVariantKey(key):key;
            return "drive_v2_"+DriveMediaPlan.sha256(variant+"|self-host-v1");
        }
        if(optimizeVideo(a,companyThreads)) return localVideoEnabled?ThreadsVideoProfile.localVariantKey(key):ThreadsVideoProfile.variantKey(key);
        return optimizeImage(a,companyThreads)?"drive_v2_"+DriveMediaPlan.sha256(key+"|threads-cloud-opt-v2"):key;
    }
    private String lookupMapping(UUID workspace,DriveMediaPlan.Asset a,boolean companyThreads){
        return DrivePersistentMapping.lookup(mappingStore(),workspace,mediaKey(workspace,a,companyThreads),()->{verifyAssetGrant(workspace,a);client(workspace).verifyRevision(a,optimizeImage(a,companyThreads));},u->validCompanyAssetUrl(workspace,a,u,companyThreads));
    }
    private Item toItem(UUID workspace,DriveMediaPlan.Asset a,boolean convert) {
        return toItem(workspace,a,convert,false);
    }
    private final java.util.concurrent.locks.ReentrantLock[] mappingLocks=java.util.stream.IntStream.range(0,64)
            .mapToObj(i->new java.util.concurrent.locks.ReentrantLock())
            .toArray(java.util.concurrent.locks.ReentrantLock[]::new);
    private Item toItem(UUID workspace,DriveMediaPlan.Asset a,boolean convert,boolean companyThreads) {
        if(convert && a.publicUrl()==null && selfHostedWrite(companyThreads)) {
            String key=mediaKey(workspace,a,companyThreads);
            var lock=mappingLocks[Math.floorMod(Objects.hash(workspace,key),mappingLocks.length)];
            if(!lock.tryLock())throw new MediaAdmissionBusy("Media mapping busy; retry later");
            try{return toItemExclusive(workspace,a,convert,companyThreads);}
            finally{lock.unlock();}
        }
        return toItemExclusive(workspace,a,convert,companyThreads);
    }
    private Item toItemExclusive(UUID workspace,DriveMediaPlan.Asset a,boolean convert,boolean companyThreads) {
        verifyAssetGrant(workspace,a);
        String url=a.publicUrl(); String status=url!=null?"DIRECT":"PLANNED";
        if(convert&&url==null) {
            String key=mediaKey(workspace,a,companyThreads);
            // All authorized service-account media use the same workspace-scoped receipt keys.
            if(persistentMappingEnabled) {
                var resolved=DrivePersistentMapping.resolve(mappingStore(),workspace,key,()->{verifyAssetGrant(workspace,a);client(workspace).verifyRevision(a,optimizeImage(a,companyThreads));},()->{
                    return uploadAsset(workspace,a,key,companyThreads);
                },u->validCompanyAssetUrl(workspace,a,u,companyThreads));
                return new Item(a.driveId(),a.name(),a.type(),a.size(),a.version(),resolved.url(),resolved.reused()?"REUSED_CACHE":"READY");
            }
            client(workspace).verifyRevision(a,optimizeImage(a,companyThreads));
            url=cache.get(key);
            if(url!=null) {
                if(!validCompanyAssetUrl(workspace,a,url,companyThreads)) throw new IllegalStateException("Invalid cached media delivery URL");
                status="REUSED_CACHE";
            }
            else {
                url=uploadAsset(workspace,a,key,companyThreads);
                if(!validCompanyAssetUrl(workspace,a,url,companyThreads)) throw new IllegalStateException("Cloudinary returned invalid delivery URL");
                cache.put(key,url); status="READY";
            }
        }
        return new Item(a.driveId(),a.name(),a.type(),a.size(),a.version(),url,status);
    }
    // Large transfers share the existing admission and maintenance gate, with a single
    // additional JVM-wide slot to bound scratch disk, heap and bandwidth.
    private final java.util.concurrent.Semaphore largeVideoSlot=new java.util.concurrent.Semaphore(1);
    private String uploadLargeVideo(UUID workspace, DriveMediaPlan.Asset asset, String key) {
        if(!largeVideoSlot.tryAcquire()) throw new MediaAdmissionBusy("Large video transfer busy; retry later");
        java.nio.file.Path temp=null;
        try {
            var root=java.nio.file.Path.of(System.getProperty("java.io.tmpdir"));
            // Keep 2 GiB spare; this is a disk safety reserve, not a Sheet limit.
            if(java.nio.file.Files.getFileStore(root).getUsableSpace()<asset.size()+2L*1024*1024*1024)
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Insufficient temporary disk space for large video");
            temp=java.nio.file.Files.createTempFile(root,"socialhub-video-", "video/quicktime".equals(asset.mime())?".mov":".mp4");
            log.info("[DRIVE CENTER] Large video download started bytes={}",asset.size());
            client(workspace).downloadLargeVideo(asset,temp);
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            log.info("[DRIVE CENTER] Large video verified; chunk upload started bytes={}",asset.size());
            String url;
            try {url=cloudinary.uploadLargeVideo(temp,key,asset.size());}
            catch(IllegalStateException e) {
                if(Thread.currentThread().isInterrupted()) throw e;
                throw new MediaUploadPending();
            }
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            log.info("[DRIVE CENTER] Large video chunk upload complete bytes={}",asset.size());
            return url;
        } catch(ApiException e) {throw e;}
        catch(java.io.IOException e) {
            if(Thread.currentThread().isInterrupted()) throw new IllegalStateException("Large video interrupted");
            log.warn("[DRIVE CENTER] Large video transfer failed type={}",e.getClass().getSimpleName());
            throw new MediaUploadPending();
        } finally {
            if(temp!=null) try { java.nio.file.Files.deleteIfExists(temp); }
            catch(java.io.IOException e) {log.warn("[DRIVE CENTER] Temporary video cleanup failed");}
            largeVideoSlot.release();
        }
    }
    // Cache only immutable revision-specific definitive rejection reasons. No cached source access grant.
    private record VideoInputRejection(CompanyThreadsLocalVideo.Reason reason,long durationMs) {}
    private final Map<String,VideoInputRejection> rejectedVideos=new LinkedHashMap<>(128,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,VideoInputRejection> e){return size()>2048;}
    };
    // Bounded, revision-keyed cooldown. Retain the precise local deferral signal during
    // cooldown; otherwise the next scan would mistake the same asset for a global wait.
    private record LocalVideoRetry(long at, LocalVideoDeferred.Reason reason) {}
    private final Map<String,LocalVideoRetry> localVideoRetry=new LinkedHashMap<>(128,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,LocalVideoRetry> e){return size()>2048;}
    };
    private void localVideoBackoff(String key,LocalVideoDeferred.Reason reason){
        synchronized(localVideoRetry){localVideoRetry.put(key,new LocalVideoRetry(System.nanoTime(),reason));}
    }
    private String uploadLocalThreadsVideo(UUID workspace,DriveMediaPlan.Asset asset,String key) {
        // Provider-neutral workspace/revision key. A newly edited Drive file can recover.
        String rejectionKey=DriveMediaPlan.assetKey(workspace,asset);
        synchronized(rejectedVideos){
            var rejected=rejectedVideos.get(rejectionKey);
            if(rejected!=null) throw new VideoRejected(rejected.reason());
        }
        synchronized(localVideoRetry){
            LocalVideoRetry last=localVideoRetry.get(key);
            if(last!=null && System.nanoTime()-last.at()<java.util.concurrent.TimeUnit.MINUTES.toNanos(5)) {
                if(last.reason()!=null) throw new LocalVideoDeferred(last.reason());
                throw new ThreadsVideoNormalizer.Pending();
            }
            localVideoRetry.remove(key);
        }
        if(!selfHostedWrite(true) && !CompanyThreadsLocalVideo.available()){
            log.warn("[DRIVE CENTER] Threads local video deferred reason=FFMPEG_NOT_INSTALLED");
            throw new ThreadsVideoNormalizer.Pending();
        }
        if(!largeVideoSlot.tryAcquire()) throw new ThreadsVideoNormalizer.Pending();
        java.nio.file.Path dir=null,original=null,prepared=null;
        String stage="TEMP";
        try {
            var root=java.nio.file.Path.of(System.getProperty("java.io.tmpdir"));
            boolean archive=selfHostedWrite(true);
            java.nio.file.Path input=null;
            if(archive){
                stage="ORIGINAL_LOOKUP";
                verifyAssetGrant(workspace,asset);
                client(workspace).verifyRevision(asset);
                input=selfHosted.findOriginal(workspace,rejectionKey,asset.size(),asset.md5());
                selfHosted.requireOriginalVideoSpace(root,input==null?asset.size():0,CompanyThreadsLocalVideo.MAX_OUTPUT);
            }else if(java.nio.file.Files.getFileStore(root).getUsableSpace()<asset.size()+CompanyThreadsLocalVideo.MAX_OUTPUT+2L*1024*1024*1024)
                throw new ThreadsVideoNormalizer.Pending();
            // Only a pre-existing verified original may use the extended encode budget.
            boolean cachedOriginal=archive && input!=null;
            dir=java.nio.file.Files.createTempDirectory(root,"socialhub-local-video-");
            prepared=dir.resolve("prepared.mp4");
            if(input==null){
                original=java.nio.file.Files.createFile(dir.resolve("input.mov"));
                stage="DOWNLOAD";
                client(workspace).downloadLargeVideo(asset,original);
                verifyAssetGrant(workspace,asset);
                client(workspace).verifyRevision(asset);
                input=original;
                if(archive){
                    stage="ORIGINAL_ARCHIVE";
                    try(var in=java.nio.file.Files.newInputStream(original)){
                        input=selfHosted.putOriginal(workspace,rejectionKey,in,asset.size(),asset.md5());
                    }
                    // Only the scratch path is deleted. Never delete the archived source.
                    java.nio.file.Files.delete(original);
                    original=null;
                    log.info("[DRIVE CENTER] Private original archived type=VIDEO bytes={}",asset.size());
                }
            }
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            stage="PREPARE";
            if(!CompanyThreadsLocalVideo.available()){
                log.warn("[DRIVE CENTER] Threads local video deferred reason=FFMPEG_NOT_INSTALLED");
                throw new ThreadsVideoNormalizer.Pending();
            }
            boolean copy;
            long prepareStarted=System.nanoTime();
            try {
                java.util.function.Consumer<CompanyThreadsLocalVideo.VerificationFailure> fallback=failure->
                    log.info("[DRIVE CENTER] Threads local video remux fallback reason={} metrics={} verification={}",
                            failure.code,failure.metrics,failure.details);
                copy=cachedOriginal?CompanyThreadsLocalVideo.prepareArchived(input,prepared,localVideoEncodeTimeoutSeconds,
                        archivedVideoEncodeTimeoutSeconds,fallback,seconds->log.info(
                                "[DRIVE CENTER] Threads archived video budget seconds={} inputBytes={}",seconds,asset.size()))
                        :CompanyThreadsLocalVideo.prepare(input,prepared,localVideoEncodeTimeoutSeconds,fallback);
            }
            catch(CompanyThreadsLocalVideo.Rejected ex){
                synchronized(rejectedVideos){rejectedVideos.put(rejectionKey,new VideoInputRejection(ex.reason,ex.durationMs));}
                if(ex.reason==CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED)
                    log.warn("[DRIVE CENTER] Threads input rejected reason={} durationMs={} maxDurationMs={} inputBytes={}",
                            ex.reason,ex.durationMs,CompanyThreadsLocalVideo.MAX_SECONDS*1000L,asset.size());
                throw new VideoRejected(ex.reason);
            }
            stage="OUTPUT";
            long size=java.nio.file.Files.size(prepared);
            log.info("[DRIVE CENTER] Threads local video prepared inputBytes={} outputBytes={} remuxed={} preset={} preparationMs={}",
                    asset.size(),size,copy,copy?"copy":CompanyThreadsLocalVideo.ENCODE_PRESET,
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-prepareStarted));
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            String url;
            try {
                url=selfHostedWrite(true)?selfHosted.putVideo(workspace,key,prepared,size)
                        :cloudinary.uploadLargeVideo(prepared,ThreadsVideoProfile.localPublicId(key),size);
            }
            catch(IllegalStateException ex){if(Thread.currentThread().isInterrupted()) throw ex;localVideoBackoff(key,null);throw new ThreadsVideoNormalizer.Pending();}
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            if(!validLocalVideoReceipt(workspace,key,url)) throw new IllegalStateException("Invalid local video delivery URL");
            return url;
        }catch(BoundedVideoBody.VerificationFailure ex){
            if(Thread.currentThread().isInterrupted()) throw new IllegalStateException("Threads video interrupted");
            var reason=LocalVideoDeferred.Reason.valueOf(ex.reason.name());
            localVideoBackoff(key,reason);
            log.warn("[DRIVE CENTER] Threads local video deferred stage=DOWNLOAD_VERIFY reason={}",reason);
            throw new LocalVideoDeferred(reason);
        }catch(CompanyThreadsLocalVideo.PreparationFailure ex){
            if(Thread.currentThread().isInterrupted()) throw new IllegalStateException("Threads video interrupted");
            var metrics=ex.metrics;
            log.warn("[DRIVE CENTER] Threads local video deferred stage={} reason={} elapsedMs={} outputBytes={} capBytes={} timeoutMs={} inputBytes={} verification={} probeRejection={}",
                    ex.stage,ex.code,metrics.elapsedMs(),metrics.outputBytes(),metrics.capBytes(),metrics.timeoutMs(),asset.size(),ex.verification,ex.probeRejection);
            // A missing executable or failed launch is a host-wide problem, not a bad row.
            if(ex.code==CompanyThreadsLocalVideo.FailureCode.PROCESS_START){
                localVideoBackoff(key,null);
                throw new ThreadsVideoNormalizer.Pending();
            }
            var reason=LocalVideoDeferred.Reason.valueOf(ex.stage.name());
            localVideoBackoff(key,reason);
            throw new LocalVideoDeferred(reason);
        }catch(java.io.IOException ex){
            if(Thread.currentThread().isInterrupted()) throw new IllegalStateException("Threads video interrupted");
            // Unknown filesystem/download failure stays fail-closed and retains the original cursor.
            localVideoBackoff(key,null);
            log.warn("[DRIVE CENTER] Threads local video deferred stage={} reason=IO type={}",stage,ex.getClass().getSimpleName());
            throw new ThreadsVideoNormalizer.Pending();
        }finally{
            for(var path:new java.nio.file.Path[]{prepared,original,dir}) if(path!=null)
                try{java.nio.file.Files.deleteIfExists(path);}catch(java.io.IOException ex){log.warn("[DRIVE CENTER] Temporary video cleanup failed");}
            largeVideoSlot.release();
        }
    }
    /** Provider selection applies only to the guarded Company Threads Drive path. */
    public boolean selfHostedThreadsWritesEnabled(){return selfHostedWrite(true);}
    public boolean validSelfHostedReceipt(UUID workspace,String key,String type,String url){
        return selfHosted!=null && selfHosted.valid(workspace,key,"REEL".equals(type)?"VIDEO":type,url);
    }
    public record ManagedMediaReceipt(String key,String url) {}

    /** Match only a current authorized Drive revision to a known legacy key.
     * Never download an arbitrary CDN URL or infer ownership from its hostname. */
    static boolean matchesLegacyMediaKey(UUID workspace,DriveMediaPlan.Asset asset,String type,String oldKey){
        if(asset.driveId()==null || !Objects.equals(asset.type(),type)) return false;
        String original=DriveMediaPlan.assetKey(workspace,asset);
        if(original.equals(oldKey)) return true;
        if("VIDEO".equals(type))
            return ThreadsVideoProfile.variantKey(original).equals(oldKey)
                    || ThreadsVideoProfile.localVariantKey(original).equals(oldKey);
        return "IMAGE".equals(type) && optimizeImage(asset,true)
                && ("drive_v2_"+DriveMediaPlan.sha256(original+"|threads-cloud-opt-v2")).equals(oldKey);
    }

    /** Exact direct-video candidate, never a changed folder membership or a different media type. */
    static boolean directVideoRevisionCandidate(String source,String type,String oldKey,DriveMediaPlan.Plan plan) {
        if (!"VIDEO".equals(type) || oldKey==null || !oldKey.matches("drive_v2_[a-f0-9]{64}")
                || !plan.ignored().isEmpty() || plan.assets().size()!=1) return false;
        var a=plan.assets().getFirst();
        var src=DriveMediaPlan.parse(source);
        return src.id()!=null && src.id().equals(a.driveId()) && source.equals(a.sourceUrl())
                && "VIDEO".equals(a.type()) && a.publicUrl()==null;
    }

    /** Only our historical Drive video receipt namespaces; never retrieve the old CDN URL. */
    static boolean legacyVideoReceipt(String oldKey,String oldUrl) {
        if(oldKey==null || !oldKey.matches("drive_v2_[a-f0-9]{64}") || !DriveMediaPlan.videoUrl(oldUrl))return false;
        var path=java.net.URI.create(oldUrl).getRawPath();
        var m=java.util.regex.Pattern.compile("/[^/]+/video/upload/("
                +java.util.regex.Pattern.quote(ThreadsVideoProfile.TRANSFORMATION)+"/)?v[0-9]+/socialhub/videos/(threads_local_)?(drive_v2_[a-f0-9]{64})[.](mp4|mov)").matcher(path);
        if(!m.matches())return false;
        String embedded=m.group(3);
        if(m.group(2)!=null)return m.group(1)==null && "mp4".equals(m.group(4)) && oldKey.equals(embedded);
        return m.group(1)==null?oldKey.equals(embedded):
                "mp4".equals(m.group(4)) && (oldKey.equals(embedded)||oldKey.equals(ThreadsVideoProfile.variantKey(embedded)));
    }

    /** A distinct recovery signal only after the authorized current direct video was resolved. */
    public static final class LegacyVideoRevisionMismatch extends ApiException {
        public LegacyVideoRevisionMismatch(){super(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");}
    }

    @Value("${app.media.drive-center.company-approved-video-revision-recovery:true}")
    private boolean approvedVideoRevisionRecovery=true;

    /** Invoked only by the unclaimed Company Threads draft path after verifying the current
     * approved row and existing binding. Never called for jobs, images, or arbitrary folders. */
    public ManagedMediaReceipt prepareApprovedCurrentSelfHostedVideo(UUID workspace,String source,String oldKey,String oldUrl) {
        authorize(workspace);
        if(!approvedVideoRevisionRecovery || !selfHostedThreadsWritesEnabled() || !legacyVideoReceipt(oldKey,oldUrl)
                || !Objects.equals(mappingStore().find(workspace,oldKey),oldUrl))
            throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
        var slot=admit(workspace,true,companyShared(true));
        try(slot;var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"WAIT_MEDIA");
            var plan=scopedPlan(workspace,new Cells(source,null),companyLimits("THREADS"));
            if(!directVideoRevisionCandidate(source,"VIDEO",oldKey,plan))
                throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
            var asset=plan.assets().getFirst();
            // Re-check the current revision even on a cached mapping; never force an overwrite.
            String key=mediaKey(workspace,asset,true);
            var item=toItem(workspace,asset,true,true);
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            if(!validSelfHostedReceipt(workspace,key,"VIDEO",item.publicUrl()))
                throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
            log.info("[DRIVE CENTER] Approved direct video current revision prepared provider=SELF_HOSTED reused={}",
                    "REUSED_CACHE".equals(item.status()));
            return new ManagedMediaReceipt(key,item.publicUrl());
        }
    }

    /** Re-resolve the same authorized Drive file after slow preparation and before binding the draft. */
    public void verifyApprovedCurrentSelfHostedVideo(UUID workspace,String source,String oldKey,String newKey,String url) {
        authorize(workspace);
        if(!approvedVideoRevisionRecovery || !selfHostedThreadsWritesEnabled())
            throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
        var slot=admit(workspace,true,companyShared(true));
        try(slot;var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"WAIT_MEDIA");
            var plan=scopedPlan(workspace,new Cells(source,null),companyLimits("THREADS"));
            if(!directVideoRevisionCandidate(source,"VIDEO",oldKey,plan))
                throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
            var asset=plan.assets().getFirst();
            verifyAssetGrant(workspace,asset);
            client(workspace).verifyRevision(asset);
            if(!Objects.equals(newKey,mediaKey(workspace,asset,true))
                    || !Objects.equals(url,mappingStore().find(workspace,newKey))
                    || !validSelfHostedReceipt(workspace,newKey,"VIDEO",url))
                throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
        }
    }

    /** Prepare one exact legacy asset, using the same admission, resource limits,
     * revision/grant checks and verified persistent mapping as new imports. */
    public ManagedMediaReceipt prepareExistingSelfHostedMedia(UUID workspace,String source,String oldKey,String type){
        authorize(workspace);
        if(!selfHostedThreadsWritesEnabled())
            throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
        String normalized="REEL".equals(type)?"VIDEO":type;
        var slot=admit(workspace,true,companyShared(true));
        try(slot;var lease=MaintenanceGate.tryEnter()){
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"WAIT_MEDIA");
            var plan=scopedPlan(workspace,new Cells(source,null),companyLimits("THREADS"));
            var choices=plan.assets().stream().filter(a->matchesLegacyMediaKey(workspace,a,normalized,oldKey)).toList();
            if(!plan.ignored().isEmpty() || choices.size()!=1) {
                if(choices.isEmpty() && directVideoRevisionCandidate(source,type,oldKey,plan))
                    throw new LegacyVideoRevisionMismatch();
                throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
            }
            var asset=choices.getFirst();
            String key=mediaKey(workspace,asset,true);
            var item=toItem(workspace,asset,true,true);
            if(!validSelfHostedReceipt(workspace,key,type,item.publicUrl()))
                throw new ApiException(HttpStatus.CONFLICT,"MEDIA_MAPPING_CHANGED");
            log.info("[DRIVE CENTER] Company Threads legacy media prepared provider=SELF_HOSTED type={} reused={}",
                    normalized,"REUSED_CACHE".equals(item.status()));
            return new ManagedMediaReceipt(key,item.publicUrl());
        }
    }
    public boolean localThreadsVideoEnabled(){return localVideoEnabled;}
    public record LocalVideoReceipt(String key,String url) {}

    /** Upgrade only an unclaimed draft's exact original/legacy Drive revision, never a changed source.
     * Caller is the guarded Company dispatcher; no post/job writes here. */
    public LocalVideoReceipt prepareExistingLocalVideo(UUID workspace,String source,String oldKey) {
        authorize(workspace);
        if(!localVideoEnabled || !persistentMappingEnabled)
            throw new ApiException(HttpStatus.CONFLICT,"VIDEO_MAPPING_INVALID");
        var slot=admit(workspace,true);
        try(slot;var lease=MaintenanceGate.tryEnter()){
            if(lease==null) throw new ThreadsVideoNormalizer.Pending();
            var plan=scopedPlan(workspace,new Cells(source,null),companyLimits("THREADS"));
            var choices=plan.assets().stream().filter(a->optimizeVideo(a,true)).filter(a->{
                String original=DriveMediaPlan.assetKey(workspace,a);
                return original.equals(oldKey)||ThreadsVideoProfile.variantKey(original).equals(oldKey);
            }).toList();
            if(!plan.ignored().isEmpty()||choices.size()!=1)
                throw new ApiException(HttpStatus.CONFLICT,"VIDEO_MAPPING_INVALID");
            var asset=choices.getFirst();
            String key=mediaKey(workspace,asset,true);
            var item=toItem(workspace,asset,true,true);
            if(!validLocalVideoReceipt(workspace,key,item.publicUrl()))
                throw new ApiException(HttpStatus.CONFLICT,"VIDEO_MAPPING_INVALID");
            return new LocalVideoReceipt(key,item.publicUrl());
        }
    }
    private final java.util.concurrent.Semaphore imageOptimizationSlot=new java.util.concurrent.Semaphore(1);
    private String uploadAsset(UUID workspace, DriveMediaPlan.Asset asset, String key, boolean companyThreads) {
        if(optimizeVideo(asset,companyThreads)) {
            if(localVideoEnabled) return uploadLocalThreadsVideo(workspace,asset,key);
            // Keep the workspace/revision-scoped original receipt. Future calls while the
            // async derivative is processing must not download/upload the original again.
            String originalKey=DriveMediaPlan.assetKey(workspace,asset);
            String original;
            if(persistentMappingEnabled) {
                original=DrivePersistentMapping.resolve(mappingStore(),workspace,originalKey,
                        ()->{verifyAssetGrant(workspace,asset);client(workspace).verifyRevision(asset);},
                        ()->uploadAsset(workspace,asset,originalKey,false),u->validAssetUrl(asset,u)).url();
            } else {
                original=cache.get(originalKey);
                if(original==null) {
                    original=uploadAsset(workspace,asset,originalKey,false);
                    verifyAssetGrant(workspace,asset);
                    client(workspace).verifyRevision(asset);
                    if(!validAssetUrl(asset,original)) throw new IllegalStateException("Invalid media delivery URL");
                    cache.put(originalKey,original);
                }
            }
            return videoNormalizer.ready(originalKey,original);
        }
        if(selfHostedWrite(companyThreads) && "IMAGE".equals(asset.type())) {
            if(!imageOptimizationSlot.tryAcquire())throw new ImagePreparationDeferred(ImagePreparationDeferred.Stage.ADMISSION,ImagePreparationDeferred.Reason.IMAGE_SLOT_BUSY);
            var stage=ImagePreparationDeferred.Stage.ORIGINAL_LOOKUP;
            try {
                // Existing bounded Drive download + checksum/revision checks. HEIF is
                // converted locally only; no implicit Cloudinary fallback.
                boolean heif=CompanyThreadsHeifDecoder.supports(asset.mime());
                if(!heif && !CompanyThreadsImageOptimizer.supports(asset.mime())) throw new UnsupportedMediaMime();
                String originalKey=DriveMediaPlan.assetKey(workspace,asset);
                verifyAssetGrant(workspace,asset);
                client(workspace).verifyRevision(asset,true);
                var archived=selfHosted.findOriginal(workspace,originalKey,asset.size(),asset.md5());
                byte[] original;
                if(archived==null){
                    stage=ImagePreparationDeferred.Stage.DOWNLOAD;
                    original=client(workspace).download(asset,true);
                    verifyAssetGrant(workspace,asset);
                    client(workspace).verifyRevision(asset,true);
                    stage=ImagePreparationDeferred.Stage.ORIGINAL_ARCHIVE;
                    try(var in=new java.io.ByteArrayInputStream(original)){
                        selfHosted.putOriginal(workspace,originalKey,in,asset.size(),asset.md5());
                    }
                    log.info("[DRIVE CENTER] Private original archived type=IMAGE bytes={}",asset.size());
                }else{
                    stage=ImagePreparationDeferred.Stage.ORIGINAL_READ;
                    if(asset.size()>CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX)throw new java.io.IOException("Image storage budget");
                    try(var in=java.nio.file.Files.newInputStream(archived)){
                        original=in.readNBytes(Math.toIntExact(asset.size())+1);
                    }
                    DriveMediaPlan.validateBytes(asset,original);
                }
                verifyAssetGrant(workspace,asset);
                client(workspace).verifyRevision(asset,true);
                stage=ImagePreparationDeferred.Stage.NORMALIZE;
                // The verified original may be JPEG declared PNG (or the reverse).
                // Preserve declared MIME in the source revision and all storage/mapping keys.
                // Strict preparation must use actual format to preserve EXIF/APNG checks.
                byte[] prepared;
                if(heif){
                    prepared=CompanyThreadsHeifDecoder.prepare(original,asset.mime(),1440,selfHosted.imageCap());
                    log.info("[DRIVE CENTER] Threads HEIF image prepared inputBytes={} outputBytes={}",asset.size(),prepared.length);
                }else{
                    String actualMime=CompanyThreadsImageOptimizer.verifiedStillMime(original,asset.mime());
                    if(!actualMime.equals(asset.mime()))
                        log.info("[DRIVE CENTER] Threads image MIME reconciled declared={} actual={} inputBytes={}",
                                asset.mime(),actualMime,asset.size());
                    prepared=CompanyThreadsImageOptimizer.prepareLarge(original,actualMime,1440,selfHosted.imageCap());
                }
                stage=ImagePreparationDeferred.Stage.DELIVERY_STORE;
                return selfHosted.putImage(workspace,key,prepared);
            }catch(java.io.IOException ex){
                if(Thread.currentThread().isInterrupted())throw new IllegalStateException("Image preparation interrupted");
                var reason=ex instanceof CompanyThreadsImageOptimizer.Rejected r
                        ?ImagePreparationDeferred.Reason.valueOf(r.reason.name())
                        :ex instanceof com.socialhub.media.selfhost.LocalMediaStore.WriterBusy
                        ?ImagePreparationDeferred.Reason.WRITER_BUSY:ImagePreparationDeferred.Reason.IO;
                log.warn("[DRIVE CENTER] Threads image deferred stage={} reason={} inputBytes={} mime={} errorType={}",
                        stage,reason,asset.size(),asset.mime(),ex.getClass().getSimpleName());
                throw new ImagePreparationDeferred(stage,reason);
            }
            finally{imageOptimizationSlot.release();}
        }
        if(optimizeImage(asset,companyThreads)) {
            if(!imageOptimizationSlot.tryAcquire()) throw new MediaUploadPending();
            try {
                byte[] original=client(workspace).download(asset,true);
                try {
                    if (original.length > 10_000_000L) {
                        byte[] prepared = CompanyThreadsImageOptimizer.prepareLarge(original,asset.mime());
                        return cloudinary.uploadThreadsPreparedImage(prepared,key);
                    }
                    return cloudinary.uploadThreadsOptimizedImage(original,key);
                } catch (java.io.IOException ex) {
                    throw new MediaUploadPending();
                }
                catch(IllegalStateException ex) {
                    if(Thread.currentThread().isInterrupted()) throw ex;
                    throw new MediaUploadPending();
                }
            } finally { imageOptimizationSlot.release(); }
        }
        if("VIDEO".equals(asset.type()) && asset.size()>CompanyMediaSizePolicy.TRANSPORT_VIDEO_MAX)
            return uploadLargeVideo(workspace,asset,key);
        byte[] bytes;
        try {
            bytes = client(workspace).download(asset);
        } catch (DriveMediaPlan.UnsupportedMimeException rejected) {
            throw new UnsupportedMediaMime();
        }
        try {
            if (DriveImageFormats.normalize(asset.mime())) return cloudinary.uploadNormalizedImage(bytes,key);
            return "IMAGE".equals(asset.type()) ? cloudinary.uploadImage(bytes,key) : cloudinary.uploadVideo(bytes,key);
        } catch(ApiException error) {
            // Preserve explicit provider status/permission/rate-limit signals.
            throw error;
        } catch(IllegalStateException error) {
            // Storage adapter wraps I/O / conversion failures. Do not expose provider bodies.
            if(Thread.currentThread().isInterrupted()) throw error;
            throw new MediaUploadPending();
        }
    }
    private boolean validCompanyAssetUrl(UUID workspace,DriveMediaPlan.Asset asset,String url,boolean companyThreads) {
        if(selfHosted!=null && selfHosted.looksManaged(url))
            return companyThreads && selfHosted.valid(workspace,mediaKey(workspace,asset,true),asset.type(),url);
        if(selfHostedWrite(companyThreads)) return false; // new namespace cannot reuse an old cloud receipt
        return optimizeVideo(asset,companyThreads)
                ? (localVideoEnabled?videoNormalizer.localReceipt(mediaKey(workspace,asset,true),url):videoNormalizer.matchesVariant(DriveMediaPlan.assetKey(workspace,asset),url))
                : validAssetUrl(asset,url);
    }
    private static boolean validAssetUrl(DriveMediaPlan.Asset asset, String url) {
        if (DriveImageFormats.normalize(asset.mime())) return CloudinaryImageUrl.isJpegDeliveryUrl(url);
        return validUrl(asset.type(),url);
    }
    private static String safeOperationReason(RuntimeException e) {
        // Fixed local messages only; never pass raw provider messages into logs.
        return switch(Objects.toString(e.getMessage(),"")) {
            case "Invalid stored media delivery URL","Invalid cached media delivery URL" -> "INVALID_CACHED_MEDIA_URL";
            case "Invalid media delivery URL","Cloudinary returned invalid delivery URL" -> "INVALID_DELIVERY_URL";
            case "Conflicting media delivery receipt" -> "MAPPING_CONFLICT";
            case "Drive revision or access changed; preview again" -> "IDENTITY_OR_ACCESS_CHANGED";
            case "Workspace Drive credentials unavailable","Drive read credentials unavailable; configure service account and Drive API" -> "DRIVE_CREDENTIALS_UNAVAILABLE";
            default -> "UNCLASSIFIED";
        };
    }
    private static String safeReason(IllegalArgumentException e) {
        // Only log a known static category, not untrusted URLs, file names or credentials.
        String reason=Objects.toString(e.getMessage(),"");
        for(String prefix:List.of("Media file count exceeds", "Drive scan exceeds", "Total Drive bytes exceeds", "Total Drive bytes exceed", "Drive file exceeds configured", "Drive file lacks download permission", "Unsupported or unknown Drive media MIME", "Drive shortcuts are not supported", "Invalid Drive media limits", "Drive folder depth exceeds", "No supported media found"))
            if(reason.startsWith(prefix)) return prefix;
        return switch(reason) {
            case "Invalid download target" -> "INVALID_DOWNLOAD_TARGET";
            case "Invalid or trashed Drive entry" -> "INVALID_OR_TRASHED_ENTRY";
            case "Ambiguous Drive parent" -> "AMBIGUOUS_PARENT";
            case "Invalid Drive parent" -> "INVALID_PARENT";
            case "Unsupported Drive shortcut or metadata" -> "SHORTCUT_OR_MISSING_MIME";
            case "Invalid Drive resource key", "Invalid resource key" -> "INVALID_RESOURCE_KEY";
            case "Invalid Drive file/folder ID or resource key", "Invalid Drive ID" -> "INVALID_SOURCE_ID_OR_KEY";
            case "Duplicate Drive URL parameter" -> "DUPLICATE_URL_PARAMETER";
            case "Drive source root is not authorized for this workspace" -> "ROOT_NOT_AUTHORIZED";
            case "Use HTTPS Google Drive or direct Cloudinary media URLs" -> "INVALID_SOURCE_URL";
            case "Drive shortcuts are not supported; share the target file/folder instead" -> "UNSUPPORTED_SHORTCUT";
            default -> "invalid input or metadata";
        };
    }
    private static boolean validUrl(String type,String url){return "IMAGE".equals(type)?CloudinaryImageUrl.isDirectImageUrl(url):DriveMediaPlan.videoUrl(url);}
}
