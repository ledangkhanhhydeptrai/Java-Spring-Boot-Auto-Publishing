package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.googlesheets.service.SheetPlatformStatus;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.media.drive.DriveMediaPlan;
import com.socialhub.media.drive.GoogleDriveMediaClient;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/** Admin-only, opt-in live Sheet/Drive metadata preview. Never downloads or uploads media. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/fanpage/multi-media")
public class FanpageMultiMediaPreviewController {
    private final AccessService access;
    private final JdbcTemplate db;
    private final GoogleSheetsPreviewService sheets;
    private final GoogleDriveMediaClient drive;
    private final FanpageMediaPreparationService preparation;
    private final ReentrantLock lock = new ReentrantLock();
    @Value("${app.facebook.sheet-run.multi-media-preview-enabled:false}") private boolean enabled;
    @Value("${app.media.drive-center.enabled:false}") private boolean driveEnabled;
    @Value("${app.facebook.sheet-run.multi-media-sheet-drive-roots-enabled:false}") private boolean sheetRootsEnabled;
    @Value("${app.media.drive-center.workspace-id:}") private String allowedWorkspace;
    @Value("${app.media.drive-center.allowed-root-ids:}") private String allowedRoots;
    @Value("${app.media.drive-center.max-files:100}") private int maxFiles;
    @Value("${app.media.drive-center.max-entries:1000}") private int maxEntries;
    @Value("${app.media.drive-center.max-depth:10}") private int maxDepth;
    @Value("${app.media.drive-center.max-image-mb:10}") private int maxImage;
    @Value("${app.media.drive-center.max-video-mb:50}") private int maxVideo;
    @Value("${app.media.drive-center.max-total-mb:250}") private int maxTotal;
    @Value("${FACEBOOK_MAX_IMAGES_PER_POST:10}") private int maxImages;
    public FanpageMultiMediaPreviewController(AccessService access, JdbcTemplate db, GoogleSheetsPreviewService sheets, GoogleDriveMediaClient drive, FanpageMediaPreparationService preparation) {
        this.access=access; this.db=db; this.sheets=sheets; this.drive=drive; this.preparation=preparation;
    }
    private record Sheet(String url, String tab) {}
    public record PartPreview(int number, String type, int mediaCount, String key) {}
    public record Preview(int row, UUID accountId, int images, int videos, int actualPosts, long driveBytes,
                          int ignoredFiles, String fingerprint, List<PartPreview> parts, boolean previewOnly) {}
    record Resolved(UUID workspace, UUID connection, int row, UUID account, String content, String date,
                    FanpageMediaPartPlan.Plan plan, long bytes, int ignored, String sourceCellsHash, String first, String second) {}
    public record PrepareRequest(String fingerprint, Boolean confirmUpload) {}
    @PostMapping("/connections/{connectionId}/rows/{row}/preview")
    public Preview preview(@PathVariable UUID workspaceId, @PathVariable UUID connectionId, @PathVariable int row) {
        var resolved=resolve(workspaceId,connectionId,row);
        var plan=resolved.plan();
        var parts=plan.parts().stream().map(p->new PartPreview(p.number(),p.type(),p.assets().size(),p.key())).toList();
        return new Preview(row,resolved.account(),plan.images(),plan.videos(),parts.size(),resolved.bytes(),resolved.ignored(),plan.fingerprint(),parts,true);
    }
    @PostMapping("/connections/{connectionId}/rows/{row}/prepare-batch")
    public FanpageMediaPreparationService.Progress prepare(@PathVariable UUID workspaceId,@PathVariable UUID connectionId,@PathVariable int row,@RequestBody PrepareRequest request) {
        access.admin(workspaceId);
        preparation.requireEnabled();
        if(request==null||!Boolean.TRUE.equals(request.confirmUpload())||request.fingerprint()==null) throw bad("Preview and confirm Cloudinary upload first");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            var resolved=resolve(workspaceId,connectionId,row);
            if(!resolved.plan().fingerprint().equals(request.fingerprint())) throw new ApiException(HttpStatus.CONFLICT,"Source plan changed; do not replace saved mapping");
            return preparation.prepare(resolved);
        }
    }
    Resolved resolve(UUID workspaceId,UUID connectionId,int row) {
        access.admin(workspaceId);
        if (!enabled) throw new ApiException(HttpStatus.FORBIDDEN, "Multi-media preview disabled");
        if (row<2 || row>10001) throw bad("Invalid Sheet row");
        if (!lock.tryLock()) throw new ApiException(HttpStatus.CONFLICT,"Multi-media preview busy");
        try (var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            var conn=db.query("SELECT spreadsheet_url,tab_name FROM google_sheet_connections WHERE id=? AND workspace_id=? AND sync_status='SYNCED'",
                    (r,n)->new Sheet(r.getString(1),r.getString(2)),connectionId,workspaceId);
            if(conn.size()!=1) throw new ApiException(HttpStatus.NOT_FOUND,"Synced Sheet connection not found");
            var c=conn.getFirst();
            if(c.tab()==null || c.tab().isBlank() || c.tab().length()>80 || c.tab().contains("'") || c.tab().contains("\r") || c.tab().contains("\n")) throw bad("Invalid Sheet tab");
            String prefix="'"+c.tab()+"'!";
            var header=read(c.url(),prefix+"A1:M1",1);
            if(!FanpageSheetBatchRows.header(header)) throw bad("Unexpected Sheet header");
            var cells=read(c.url(),prefix+"A"+row+":M"+row,row);
            return resolveCells(workspaceId,connectionId,row,header,cells);
        } catch(IllegalArgumentException e) { throw bad("Invalid media plan; check source format, media limits and authorized Drive roots"); }
        finally { lock.unlock(); }
    }
    Resolved resolveCells(UUID workspaceId,UUID connectionId,int row,List<String> header,List<String> cells) {
        access.admin(workspaceId);
        if(!enabled || row<2 || row>10001 || !FanpageSheetBatchRows.header(header)) throw bad("Invalid or disabled Fanpage media source");
        try {
            String content=FanpageSheetBatchRows.cell(cells,1), topic=FanpageSheetBatchRows.topic(FanpageSheetBatchRows.cell(cells,2));
            String f=FanpageSheetBatchRows.cell(cells,5);
            if(!FanpageSheetBatchRows.dateValid(f)) throw bad("Invalid Sheet date");
            if(!SheetPlatformStatus.fanpageEligible(FanpageSheetBatchRows.cell(cells,6),FanpageSheetBatchRows.cell(cells,7),FanpageSheetBatchRows.cell(cells,8),FanpageSheetBatchRows.cell(cells,11))) throw bad("Row is not eligible for Fanpage preview");
            var accounts=db.query("SELECT id,display_name FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE' AND status='CONNECTED'",
                    (r,n)->new FanpageSheetBatchRows.Page(r.getObject(1,UUID.class),r.getString(2)),workspaceId);
            var matching=accounts.stream().filter(a->FanpageSheetBatchRows.norm(a.name()).equals(topic)).toList();
            if(matching.size()!=1) throw bad("Topic does not identify one connected Fanpage");
            String first=FanpageSheetBatchRows.cell(cells,3), second=FanpageSheetBatchRows.cell(cells,4);
            List<DriveMediaPlan.Asset> assets=List.of(); String sourceHash=DriveMediaPlan.sha256(""); long bytes=0; int ignored=0;
            if(!first.isBlank() || !second.isBlank()) {
                Set<String> roots=new HashSet<>();
                if(driveEnabled && workspaceId.toString().equals(allowedWorkspace.strip())) {
                    if(sheetRootsEnabled) roots.addAll(sourceRoots(first,second));
                    for(String root:allowedRoots.split(",")) if(!root.isBlank()) {
                        if(!DriveMediaPlan.validId(root.strip())) throw bad("Invalid configured Drive root"); roots.add(root.strip());
                    }
                }
                var media=DriveMediaPlan.plan(first,second,roots,drive,new DriveMediaPlan.Limits(maxFiles,maxEntries,maxDepth,maxImage*1048576L,maxVideo*1048576L,maxTotal*1048576L));
                assets=media.assets(); sourceHash=media.fingerprint(); bytes=media.bytes(); ignored=media.ignored().size();
            }
            UUID account=matching.getFirst().id();
            var plan=FanpageMediaPartPlan.plan(workspaceId,connectionId,row,content,FanpageSheetBatchRows.explicitType(cells,FanpageSheetBatchRows.mediaColumn(header)),
                    DriveMediaPlan.sha256(sourceHash+"|"+account+"|"+f),assets,Math.min(maxImages,10));
            return new Resolved(workspaceId,connectionId,row,account,content,f,plan,bytes,ignored, com.socialhub.googlesheets.service.FanpageMediaSource.hash(header,cells),first,second);
        } catch(IllegalArgumentException e) { throw bad("Invalid media plan; check source format, media limits and authorized Drive roots"); }
    }
    static Set<String> sourceRoots(String first,String second) {
        Set<String> roots=new HashSet<>();
        for(String value:List.of(first,second))for(String raw:value.split("\\R"))if(!raw.isBlank()) {
            var source=DriveMediaPlan.parse(raw.strip());if(source.id()!=null)roots.add(source.id());
        }
        return Set.copyOf(roots);
    }
    private List<String> read(String url,String range,int row) {
        return sheets.preview(new GoogleSheetsDto.PreviewRequest(url,range)).rows().stream()
                .filter(r->r.rowNumber()==row).findFirst().orElseThrow(()->bad("Sheet row missing")).cells();
    }
    private static ApiException bad(String message) {return new ApiException(HttpStatus.BAD_REQUEST,message);}
}
