package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.media.drive.DriveMediaCenterService;
import com.socialhub.media.drive.DriveMediaPlan;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/** Persist an immutable source-to-parts mapping and ready media. No Posts/jobs/runs or Sheet writes. */
@Service
public class FanpageMediaPreparationService {
    private final JdbcTemplate db;
    private final AccessService access;
    private final DriveMediaCenterService drive;
    private final TransactionTemplate tx;
    private final ReentrantLock lock=new ReentrantLock();
    @Value("${app.facebook.sheet-run.multi-media-preparation-enabled:false}") private boolean enabled;
    @Value("${app.facebook.sheet-run.test-publish-time:09:00}") private String publishTime;
    public FanpageMediaPreparationService(JdbcTemplate db,AccessService access,DriveMediaCenterService drive,PlatformTransactionManager manager) {
        this.db=db;this.access=access;this.drive=drive;this.tx=new TransactionTemplate(manager);
    }
    public record Progress(UUID preparationId,int row,int parts,int totalMedia,int readyMedia,boolean readyForPlanning,List<Instant> proposedSlots,boolean publishingEnabled) {}
    private record Parent(UUID excel,UUID post,UUID imported) {}
    private record Saved(UUID id,UUID excel,UUID post,UUID imported,UUID account,String fingerprint,int parts) {}
    private record Pending(int part,int number,String key,String type,String url) {}
    void requireEnabled(){if(!enabled) throw new ApiException(HttpStatus.FORBIDDEN,"Multi-media preparation disabled");}
    private static ApiException blocked(String message){return new ApiException(HttpStatus.CONFLICT,message);}
    static LocalDate sourceDate(String value){
        for(String fmt:List.of("d-M-uuuu","d/M/uuuu","uuuu-MM-dd")) try{return LocalDate.parse(value,DateTimeFormatter.ofPattern(fmt).withResolverStyle(ResolverStyle.STRICT));}catch(java.time.DateTimeException ignored){}
        throw blocked("Invalid original source date");
    }
    Progress prepare(FanpageMultiMediaPreviewController.Resolved source) {
        requireEnabled(); access.admin(source.workspace());
        if(source.plan().parts().isEmpty() || source.plan().parts().stream().anyMatch(p->p.assets().isEmpty())) throw blocked("Use existing Fanpage workflow for TEXT rows");
        if(!lock.tryLock()) throw blocked("Fanpage preparation already running");
        try {
            UUID id=Objects.requireNonNull(tx.execute(s->ensureLedger(source)));
            Map<String,DriveMediaPlan.Asset> assets=new HashMap<>();
            for(var part:source.plan().parts()) for(var a:part.assets()) {
                if(assets.put(FanpageMediaPreparationRules.key(source.workspace(),a),a)!=null) throw blocked("Duplicate asset key");
            }
            // One bounded request, persists each success before moving on. No global Drive preview cursor.
            var missing=db.query("""
                SELECT part_number,asset_number,asset_key,media_type,public_url FROM fanpage_media_part_assets
                WHERE preparation_id=? AND public_url IS NULL ORDER BY part_number,asset_number LIMIT 5
                """,(r,n)->new Pending(r.getInt(1),r.getInt(2),r.getString(3),r.getString(4),r.getString(5)),id);
            long bytes=0;
            for(var item:missing) {
                var asset=assets.get(item.key());
                if(asset==null||!item.type().equals(asset.type())||asset.driveId()==null) throw blocked("Saved asset does not match source");
                if(bytes>0 && ("VIDEO".equals(asset.type())||bytes+asset.size()>30L*1048576)) break;
                bytes+=asset.size();
                drive.verifyPreparedAsset(source.workspace(),asset);
                String url=cache(source.workspace(),item.key(),item.type());
                if(url==null) {
                    try { url=drive.convertPreparedAsset(source.workspace(),asset,FanpageMultiMediaPreviewController.sourceRoots(source.first(),source.second())); }
                    catch(ApiException ex){throw ex;}
                    catch(RuntimeException ex){throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Media conversion not confirmed; retry same preparation after provider review");}
                }
                if(!FanpageMediaPreparationRules.validUrl(item.type(),url)) throw blocked("Invalid delivery URL");
                final String confirmed=url;
                tx.executeWithoutResult(s->{
                    if(!id.equals(ensureLedger(source))) throw blocked("Preparation changed");
                    db.update("""
                        INSERT INTO fanpage_media_asset_cache(workspace_id,asset_key,media_type,public_url) VALUES (?,?,?,?)
                        ON CONFLICT(workspace_id,asset_key) DO NOTHING
                        """,source.workspace(),item.key(),item.type(),confirmed);
                    if(!confirmed.equals(cache(source.workspace(),item.key(),item.type()))) throw blocked("Conflicting asset receipt");
                    int updated=db.update("""
                        UPDATE fanpage_media_part_assets SET public_url=? WHERE preparation_id=? AND part_number=? AND asset_number=?
                          AND asset_key=? AND media_type=? AND (public_url IS NULL OR public_url=?)
                        """,confirmed,id,item.part(),item.number(),item.key(),item.type(),confirmed);
                    if(updated!=1) throw blocked("Asset mapping changed");
                });
                if("VIDEO".equals(asset.type())) break;
            }
            int ready=Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM fanpage_media_part_assets WHERE preparation_id=? AND public_url IS NOT NULL",Integer.class,id));
            int count=assets.size();
            List<Instant> slots=List.of();
            if(ready==count) {
                var policy=FanpageSchedulePolicy.read(db,source.workspace(),source.connection());
                ZoneId vn=ZoneId.of("Asia/Ho_Chi_Minh");
                Instant start=ZonedDateTime.now(vn).plusMinutes(21).truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toInstant();
                LocalDate original=sourceDate(source.date());
                if(original.isAfter(start.atZone(vn).toLocalDate())) start=original.atTime(LocalTime.parse(publishTime)).atZone(vn).toInstant();
                var occupied=db.query("""
                    SELECT CASE WHEN status='PUBLISHED' THEN published_at ELSE scheduled_at END AS at
                    FROM publishing_jobs WHERE social_account_id=? AND ((status IN ('PENDING','PROCESSING','RETRY') AND scheduled_at IS NOT NULL)
                       OR (status='PUBLISHED' AND published_at>=?))
                    """,(r,n)->r.getObject(1,OffsetDateTime.class).toInstant(),source.account(),start.atZone(vn).toLocalDate().minusDays(1).atStartOfDay(vn).toOffsetDateTime());
                slots=FanpageMediaPreparationRules.slots(start,source.plan().parts().size(),policy.intervalMinutes(),policy.maxPostsPerDay(),occupied);
            }
            return new Progress(id,source.row(),source.plan().parts().size(),count,ready,ready==count,slots,false);
        } finally {lock.unlock();}
    }
    private String cache(UUID workspace,String key,String type) {
        var cached=db.query("SELECT public_url FROM fanpage_media_asset_cache WHERE workspace_id=? AND asset_key=? AND media_type=?",(r,n)->r.getString(1),workspace,key,type);
        return cached.isEmpty()?null:cached.getFirst();
    }
    private UUID ensureLedger(FanpageMultiMediaPreviewController.Resolved source) {
        var parent=db.query("""
            SELECT r.id,p.id,e.id FROM google_sheet_resolved_rows m
            JOIN excel_import_rows r ON r.id=m.excel_row_id AND r.post_id=m.post_id
            JOIN excel_imports e ON e.id=m.import_id AND e.id=r.import_id AND e.workspace_id=m.workspace_id
            JOIN posts p ON p.id=r.post_id AND p.workspace_id=e.workspace_id
            JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=e.workspace_id
            JOIN google_sheet_connections c ON c.id=m.connection_id AND c.workspace_id=m.workspace_id
            WHERE m.workspace_id=? AND m.connection_id=? AND m.sheet_row_number=? AND p.content=? AND a.id=?
              AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED' AND c.sync_status='SYNCED'
              AND r.processing_status IN ('IMPORTED','AUTO_BLOCKED') AND r.source_publish_date=?
              AND p.status IN ('DRAFT','READY','SCHEDULED') AND p.approval_status IN ('NOT_SUBMITTED','PENDING_APPROVAL','APPROVED')
              AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id AND j.social_account_id=a.id)
            FOR UPDATE OF r,p,a
            """,(r,n)->new Parent(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getObject(3,UUID.class)),source.workspace(),source.connection(),source.row(),source.content(),source.account(),sourceDate(source.date()));
        if(parent.size()!=1) throw blocked("No unique eligible linked Excel parent; no job created");
        var p=parent.getFirst();
        var expected=FanpageSheetAuditController.mediaUrls(source.first(),source.second());
        var refs=db.query("SELECT source_url,public_url FROM post_media WHERE post_id=? ORDER BY display_order,id",(rs,n)->new FanpageSheetAuditController.MediaRef(rs.getString(1),rs.getString(2)),p.post());
        if(!FanpageSheetAuditController.sameMedia(expected,refs)) throw blocked("Original Excel media differs from live Sheet");
        var saved=db.query("""
            SELECT id,excel_row_id,parent_post_id,import_id,account_id,fingerprint,part_count FROM fanpage_media_preparations
            WHERE connection_id=? AND source_row=? AND workspace_id=? FOR UPDATE
            """,(r,n)->new Saved(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getObject(3,UUID.class),r.getObject(4,UUID.class),r.getObject(5,UUID.class),r.getString(6),r.getInt(7)),source.connection(),source.row(),source.workspace());
        if(!saved.isEmpty()) {
            var existing=saved.getFirst();
            if(!existing.excel().equals(p.excel())||!existing.post().equals(p.post())||!existing.imported().equals(p.imported())||!existing.account().equals(source.account())||!existing.fingerprint().equals(source.plan().fingerprint())||existing.parts()!=source.plan().parts().size()) throw blocked("Existing preparation differs; manual reconciliation required");
            if(db.update("UPDATE fanpage_media_preparations SET source_cells_hash=? WHERE id=? AND (source_cells_hash IS NULL OR source_cells_hash=?)",source.sourceCellsHash(),existing.id(),source.sourceCellsHash())!=1) throw blocked("Source cells changed");
            return existing.id();
        }
        UUID id=UUID.randomUUID();
        db.update("""
            INSERT INTO fanpage_media_preparations(id,workspace_id,connection_id,import_id,excel_row_id,parent_post_id,account_id,source_row,fingerprint,source_date,content,part_count,actor_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,id,source.workspace(),source.connection(),p.imported(),p.excel(),p.post(),source.account(),source.row(),source.plan().fingerprint(),source.date(),source.content(),source.plan().parts().size(),access.userId());
        db.update("UPDATE fanpage_media_preparations SET source_cells_hash=? WHERE id=?",source.sourceCellsHash(),id);
        for(var part:source.plan().parts()) {
            db.update("INSERT INTO fanpage_media_parts(preparation_id,part_number,part_key,media_type,asset_count) VALUES (?,?,?,?,?)",id,part.number(),part.key(),part.type(),part.assets().size());
            int number=0;
            for(var a:part.assets()) {
                String key=FanpageMediaPreparationRules.key(source.workspace(),a);
                String url=a.publicUrl();
                if(url==null) url=cache(source.workspace(),key,a.type());
                if(url!=null&&!FanpageMediaPreparationRules.validUrl(a.type(),url)) throw blocked("Invalid cached delivery URL");
                db.update("INSERT INTO fanpage_media_part_assets(preparation_id,part_number,asset_number,asset_key,media_type,public_url) VALUES (?,?,?,?,?,?)",id,part.number(),++number,key,a.type(),url);
            }
        }
        return id;
    }
}
