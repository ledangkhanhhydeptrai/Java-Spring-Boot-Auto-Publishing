package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsDto;
import com.socialhub.googlesheets.service.FanpageMediaSource;
import com.socialhub.googlesheets.service.GoogleSheetsPreviewService;
import com.socialhub.googlesheets.service.SheetPlatformStatus;
import com.socialhub.post.dto.PostDto;
import com.socialhub.post.service.interfaces.PostService;
import com.socialhub.postapproval.service.interfaces.PostApprovalService;
import com.socialhub.publishingjob.service.interfaces.PublishingJobService;
import com.socialhub.publishingjob.bulk.service.FanpageSheetRunScope;
import com.socialhub.security.AccessService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.BooleanSupplier;

/** The existing authorized Start orchestrator calls this service; it never calls Meta. */
@Service
public class FanpageMultiMediaRunService {
    @org.springframework.beans.factory.annotation.Value("${app.facebook.sheet-run.source-target:}")
    private String sourceTarget;
    private static final ZoneId VN=ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int RUN_LIMIT=10000;
    private final JdbcTemplate db;
    private final AccessService access;
    private final GoogleSheetsPreviewService sheets;
    private final FanpageMultiMediaPreviewController preview;
    private final FanpageMediaPreparationService preparation;
    private final PostService posts;
    private final PostApprovalService approvals;
    private final PublishingJobService jobs;
    @PersistenceContext private EntityManager em;
    @Value("${app.facebook.sheet-run.multi-media-live-enabled:false}") private boolean enabled;
    @Value("${app.facebook.sheet-run.test-publish-time:09:00}") private String publishTime;
    @Value("${FACEBOOK_MAX_IMAGES_PER_POST:10}") private int maxImages;

    public FanpageMultiMediaRunService(JdbcTemplate db,AccessService access,GoogleSheetsPreviewService sheets,
              FanpageMultiMediaPreviewController preview,FanpageMediaPreparationService preparation,
              PostService posts,PostApprovalService approvals,PublishingJobService jobs) {
        this.db=db;this.access=access;this.sheets=sheets;this.preview=preview;this.preparation=preparation;
        this.posts=posts;this.approvals=approvals;this.jobs=jobs;
    }
    public boolean enabled(){return enabled;}
    private static ApiException blocked(String message){return new ApiException(HttpStatus.CONFLICT,message);}
    public record Prepared(UUID id,int row,int count) {}
    private record Source(int row,UUID account) {}
    private record Parent(UUID id,UUID account,UUID post,UUID excel,int row,String content,String date,String hash,int count,String topic) {}
    private record Part(int number,String key,String type,int count,UUID job) {}
    private record Asset(int number,String type,String url) {}
    private record Pending(UUID job,UUID account,UUID post,String date,int row,int part) {}
    private record LiveRow(int row,UUID account,String hash) {}

    /** Snapshot live cells in 200-row blocks; do not issue two Google requests per Excel row. */
    private Map<Integer,List<String>> cells(UUID w,UUID c,String url,Collection<Integer> rows) {
        String tab=db.queryForObject("SELECT tab_name FROM google_sheet_connections WHERE id=? AND workspace_id=? AND sync_status='SYNCED'",String.class,c,w);
        if(tab==null||tab.isBlank()||tab.contains("'")||tab.contains("\n")||tab.contains("\r")) throw blocked("Invalid Sheet tab");
        Set<Integer> blocks=new TreeSet<>();blocks.add(1);
        for(int row:rows){if(row<2||row>10001)throw blocked("Invalid Sheet row");blocks.add(1+((row-1)/200)*200);}
        Map<Integer,List<String>> out=new HashMap<>();
        for(int first:blocks){
            var response=sheets.preview(w, new GoogleSheetsDto.PreviewRequest(url,"'"+tab+"'!A"+first+":M"+(first+199)));
            for(var row:response.rows())if(out.putIfAbsent(row.rowNumber(),row.cells())!=null)throw blocked("Duplicate Sheet row");
        }
        if(!FanpageSheetBatchRows.header(out.get(1)))throw blocked("Invalid Sheet header");
        return out;
    }

    /** Only rows needing the new path are picked. Legacy single-part Cloudinary/TEXT stays unchanged. */
    List<Prepared> prepare(UUID w,UUID c,String url,BooleanSupplier stillPreparing) {
        if(!enabled)return List.of();
        access.admin(w);preparation.requireEnabled();
        var sources=db.query("""
            SELECT m.sheet_row_number,e.social_account_id FROM google_sheet_resolved_rows m
            JOIN excel_import_rows r ON r.id=m.excel_row_id AND r.import_id=m.import_id AND r.post_id=m.post_id
            JOIN excel_imports e ON e.id=m.import_id AND e.workspace_id=m.workspace_id
            JOIN posts p ON p.id=m.post_id AND p.workspace_id=m.workspace_id
            JOIN social_accounts a ON a.id=e.social_account_id AND a.workspace_id=m.workspace_id
            LEFT JOIN fanpage_media_preparations f ON f.excel_row_id=r.id
            WHERE m.workspace_id=? AND m.connection_id=? AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
              AND r.processing_status IN ('IMPORTED','AUTO_BLOCKED')
              AND NOT EXISTS(SELECT 1 FROM publishing_jobs x WHERE x.post_id=p.id AND x.social_account_id=a.id)
              AND NOT EXISTS(SELECT 1 FROM fanpage_media_parts t WHERE t.preparation_id=f.id AND t.publishing_job_id IS NOT NULL)
              AND (f.id IS NOT NULL OR EXISTS(SELECT 1 FROM post_media pm WHERE pm.post_id=p.id AND pm.source_url ~* '^https://(www\\.)?drive\\.google\\.com/')
                OR (SELECT count(*) FROM post_media pm WHERE pm.post_id=p.id AND pm.media_type='IMAGE')>?
                OR ((SELECT count(*) FROM post_media pm WHERE pm.post_id=p.id)>1 AND EXISTS(SELECT 1 FROM post_media pm WHERE pm.post_id=p.id AND pm.media_type<>'IMAGE')))
            ORDER BY m.sheet_row_number
            """,(rs,n)->new Source(rs.getInt(1),rs.getObject(2,UUID.class)),w,c,Math.min(10,maxImages));
        if(sources.isEmpty())return List.of();
        var live=cells(w,c,url,sources.stream().map(Source::row).toList());
        List<Prepared> out=new ArrayList<>();int total=0;
        for(var source:sources){
            if(!stillPreparing.getAsBoolean())return List.of();
            var row=live.get(source.row());
            if(row==null)throw blocked("Missing Sheet row "+source.row());
            // An existing I might have been entered by the user; do not create replacement jobs.
            if(!FanpageSheetBatchRows.cell(row,8).isBlank())throw blocked("Existing Facebook link at source row "+source.row());
            var resolved=preview.resolveCells(w,c,source.row(),live.get(1),row);
            if(!source.account().equals(resolved.account()))throw blocked("Fanpage mapping changed at row "+source.row());
            int count=resolved.plan().parts().size();
            if(total+count>RUN_LIMIT)break;
            int previous=-1;
            while(stillPreparing.getAsBoolean()){
                var progress=preparation.prepare(resolved);
                if(progress.readyForPlanning()){
                    out.add(new Prepared(progress.preparationId(),source.row(),count));total+=count;break;
                }
                if(progress.readyMedia()<=previous)throw blocked("Media conversion made no progress at row "+source.row());
                previous=progress.readyMedia();
            }
        }
        return stillPreparing.getAsBoolean()?List.copyOf(out):List.of();
    }
    private void transaction(){if(!enabled||!TransactionSynchronizationManager.isActualTransactionActive())throw blocked("Multi-media live transaction required");FanpageSheetRunScope.lock(db);}
    private Parent parent(UUID w,UUID c,UUID id){
        var rows=db.query("""
            SELECT f.id,f.account_id,f.parent_post_id,f.excel_row_id,f.source_row,f.content,f.source_date,f.source_cells_hash,f.part_count,p.topic
            FROM fanpage_media_preparations f JOIN posts p ON p.id=f.parent_post_id AND p.workspace_id=f.workspace_id AND p.content=f.content
            JOIN google_sheet_resolved_rows m ON m.connection_id=f.connection_id AND m.workspace_id=f.workspace_id AND m.import_id=f.import_id AND m.excel_row_id=f.excel_row_id AND m.post_id=f.parent_post_id AND m.sheet_row_number=f.source_row
            JOIN excel_import_rows r ON r.id=f.excel_row_id AND r.post_id=f.parent_post_id AND r.import_id=f.import_id
            JOIN excel_imports e ON e.id=f.import_id AND e.workspace_id=f.workspace_id AND e.social_account_id=f.account_id
            JOIN social_accounts a ON a.id=f.account_id AND a.workspace_id=f.workspace_id AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
            WHERE f.id=? AND f.workspace_id=? AND f.connection_id=? AND f.source_cells_hash IS NOT NULL
             AND r.processing_status IN ('IMPORTED','AUTO_BLOCKED') AND p.approval_status IN ('NOT_SUBMITTED','PENDING_APPROVAL','APPROVED')
             AND p.status IN ('DRAFT','READY','SCHEDULED')
             AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id AND j.social_account_id=a.id)
            FOR UPDATE OF f,p,r,a
            """,(rs,n)->new Parent(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getObject(4,UUID.class),rs.getInt(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getInt(9),rs.getString(10)),id,w,c);
        if(rows.size()!=1)throw blocked("Prepared source changed");return rows.getFirst();
    }
    private Instant earliest(String date,Instant base){
        LocalDate original=FanpageMediaPreparationService.sourceDate(date);
        Instant desired=original.atTime(LocalTime.parse(publishTime)).atZone(VN).toInstant();
        return desired.isAfter(base)?desired:base;
    }
    private List<Instant> occupied(UUID account,Instant start,UUID excludeRun){
        return new ArrayList<>(db.query("""
            SELECT CASE WHEN j.status='PUBLISHED' THEN COALESCE(j.published_at,j.scheduled_at) ELSE j.scheduled_at END
            FROM publishing_jobs j WHERE j.social_account_id=? AND ((j.status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW') AND j.scheduled_at IS NOT NULL)
              OR (j.status='PUBLISHED' AND COALESCE(j.published_at,j.scheduled_at)>=?))
              AND NOT (j.status='PENDING' AND EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id AND b.bulk_run_id=CAST(? AS uuid)))
            """,(rs,n)->rs.getObject(1,OffsetDateTime.class).toInstant(),account,start.atZone(VN).toLocalDate().minusDays(1).atStartOfDay(VN).toOffsetDateTime(),excludeRun));
    }
    private void verifyLive(UUID w,UUID c,Map<Integer,List<String>> live,List<LiveRow> rows){
        var pages=db.query("SELECT id,display_name FROM social_accounts WHERE workspace_id=? AND platform='FACEBOOK_PAGE' AND status='CONNECTED'",(rs,n)->new FanpageSheetBatchRows.Page(rs.getObject(1,UUID.class),rs.getString(2)),w);
        for(var row:rows){
            var source=live.get(row.row());
            if(source==null||!row.hash().equals(FanpageMediaSource.hash(live.get(1),source))||!SheetPlatformStatus.fanpageEligible(FanpageSheetBatchRows.cell(source,6),FanpageSheetBatchRows.cell(source,7),FanpageSheetBatchRows.cell(source,8),FanpageSheetBatchRows.cell(source,11)))throw blocked("Sheet content, media, date or status changed at row "+row.row());
            var targets=FanpageSheetBatchRows.matchingPages(pages,FanpageSheetBatchRows.cell(source,2),
                    FanpageSheetBatchRows.configuredTarget(sourceTarget,w,c));
            if(targets.size()!=1||!targets.getFirst().id().equals(row.account()))throw blocked("Page changed at row "+row.row());
        }
    }
    /** All children, jobs, bulk membership and gate are committed together by the Start transaction. */
    List<UUID> materialize(UUID w,UUID c,String url,List<Prepared> prepared){
        transaction();access.admin(w);
        if(prepared.isEmpty()||prepared.stream().mapToInt(Prepared::count).sum()>RUN_LIMIT)throw blocked("Invalid prepared batch");
        var live=cells(w,c,url,prepared.stream().map(Prepared::row).toList());
        List<Parent> parents=new ArrayList<>();
        for(var item:prepared){var p=parent(w,c,item.id());if(p.row()!=item.row()||p.count()!=item.count())throw blocked("Prepared source changed");parents.add(p);}
        verifyLive(w,c,live,parents.stream().map(p->new LiveRow(p.row(),p.account(),p.hash())).toList());
        var policy=FanpageSchedulePolicy.read(db,w,c);
        Instant base=ZonedDateTime.now(VN).plusMinutes(21).truncatedTo(ChronoUnit.MINUTES).toInstant();
        Map<UUID,List<Instant>> used=new HashMap<>();List<UUID> result=new ArrayList<>();
        for(var p:parents){
            var parts=db.query("SELECT part_number,part_key,media_type,asset_count,publishing_job_id FROM fanpage_media_parts WHERE preparation_id=? ORDER BY part_number FOR UPDATE",(rs,n)->new Part(rs.getInt(1),rs.getString(2),rs.getString(3),rs.getInt(4),rs.getObject(5,UUID.class)),p.id());
            if(parts.size()!=p.count()||parts.stream().anyMatch(x->x.job()!=null))throw blocked("Part jobs already exist or mapping is incomplete");
            List<Instant> slots=used.computeIfAbsent(p.account(),a->occupied(a,base,null));
            var allocation=FanpageMediaPreparationRules.slots(earliest(p.date(),base),parts.size(),policy.intervalMinutes(),policy.maxPostsPerDay(),slots);
            slots.addAll(allocation);
            for(int i=0;i<parts.size();i++){
                var part=parts.get(i);if(part.number()!=i+1)throw blocked("Part order changed");
                var assets=db.query("SELECT asset_number,media_type,public_url FROM fanpage_media_part_assets WHERE preparation_id=? AND part_number=? ORDER BY asset_number",(rs,n)->new Asset(rs.getInt(1),rs.getString(2),rs.getString(3)),p.id(),part.number());
                if(assets.size()!=part.count()||assets.isEmpty())throw blocked("Part assets missing");
                UUID child=posts.create(w,new PostDto.Create(p.topic(),p.content(),"READY",null)).id();em.flush();
                int order=0;
                for(var asset:assets){
                    String expected="IMAGE".equals(part.type())?"IMAGE":"VIDEO";
                    if(asset.number()!=order+1||!expected.equals(asset.type())||!FanpageMediaPreparationRules.validUrl(asset.type(),asset.url()))throw blocked("Unready or invalid part asset");
                    db.update("INSERT INTO post_media(post_id,source_url,public_url,media_type,display_order) VALUES (?,?,?,?,?)",child,asset.url(),asset.url(),part.type(),order++);
                }
                approvals.submit(child);approvals.approve(child);
                UUID job=jobs.create(child,p.account(),allocation.get(i).atOffset(ZoneOffset.UTC)).id();em.flush();
                if(db.update("UPDATE fanpage_media_parts SET child_post_id=?,publishing_job_id=? WHERE preparation_id=? AND part_number=? AND child_post_id IS NULL AND publishing_job_id IS NULL",child,job,p.id(),part.number())!=1)throw blocked("Part job was already assigned");
                result.add(job);
            }
            // Keep parent Post/media untouched for Threads. Only Fanpage child jobs are authorized.
            if(db.update("UPDATE excel_import_rows SET processing_status='AUTO_SCHEDULED' WHERE id=? AND processing_status IN ('IMPORTED','AUTO_BLOCKED')",p.excel())!=1)throw blocked("Excel parent state changed");
        }
        em.flush();
        return List.copyOf(result);
    }
    boolean isMultiRun(UUID run){return run!=null&&Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b JOIN fanpage_media_parts p ON p.publishing_job_id=b.publishing_job_id WHERE b.bulk_run_id=?)",Boolean.class,run));}
    /** Existing Resume gate calls this instead of the legacy one-job-per-row validator. */
    void validateRun(UUID w,UUID c,String url,UUID run){
        transaction();
        long total=Objects.requireNonNull(db.queryForObject("SELECT count(*) FROM facebook_bulk_run_jobs WHERE bulk_run_id=?",Long.class,run));
        var linked=db.query("""
            SELECT DISTINCT v.source_row,v.account_id,v.source_cells_hash FROM facebook_bulk_run_jobs b
            JOIN fanpage_media_job_sources v ON v.publishing_job_id=b.publishing_job_id
            JOIN publishing_jobs j ON j.id=b.publishing_job_id
            WHERE b.bulk_run_id=? AND v.workspace_id=? AND v.connection_id=? AND j.status='PENDING'
            """,(rs,n)->new LiveRow(rs.getInt(1),rs.getObject(2,UUID.class),rs.getString(3)),run,w,c);
        long valid=Objects.requireNonNull(db.queryForObject("""
            SELECT count(*) FROM facebook_bulk_run_jobs b JOIN fanpage_media_job_sources v ON v.publishing_job_id=b.publishing_job_id
            JOIN publishing_jobs j ON j.id=b.publishing_job_id
            WHERE b.bulk_run_id=? AND v.workspace_id=? AND v.connection_id=? AND (j.status='PUBLISHED' OR
              (j.status='PENDING' AND j.attempt_count=0 AND j.scheduled_at>now() AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
               AND j.processing_started_at IS NULL AND j.locked_until IS NULL AND j.next_retry_at IS NULL))
            """,Long.class,run,w,c));
        if(total<1||total>RUN_LIMIT||valid!=total||linked.isEmpty())throw blocked("Multi-media run contains invalid, attempted or missing parts");
        verifyLive(w,c,cells(w,c,url,linked.stream().map(LiveRow::row).toList()),linked);
    }
    /** Only a disabled existing run, only never-attempted pending parts, no changes to published jobs. */
    void repack(UUID w,UUID c,UUID run){
        transaction();access.admin(w);
        var gates=db.query("SELECT g.run_id FROM fanpage_pilot_control g JOIN facebook_bulk_runs b ON b.id=g.run_id WHERE g.run_id=? AND g.workspace_id=? AND g.connection_id=? AND NOT g.enabled AND b.status='RUNNING' FOR UPDATE OF g,b",(rs,n)->rs.getObject(1,UUID.class),run,w,c);
        if(gates.size()!=1)throw blocked("Pause multi-media run first");
        long all=Objects.requireNonNull(db.queryForObject("SELECT count(*) FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id WHERE b.bulk_run_id=? AND j.status<>'PUBLISHED'",Long.class,run));
        var pending=db.query("""
            SELECT j.id,j.social_account_id,j.post_id,v.source_date,v.source_row,v.part_number FROM facebook_bulk_run_jobs b
            JOIN publishing_jobs j ON j.id=b.publishing_job_id JOIN fanpage_media_job_sources v ON v.publishing_job_id=j.id
            WHERE b.bulk_run_id=? AND v.workspace_id=? AND v.connection_id=? AND j.status='PENDING' AND j.attempt_count=0
             AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL AND j.locked_until IS NULL AND j.processing_started_at IS NULL AND j.next_retry_at IS NULL
            ORDER BY v.source_row,v.part_number FOR UPDATE OF j
            """,(rs,n)->new Pending(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getInt(5),rs.getInt(6)),run,w,c);
        if(pending.isEmpty()||pending.size()!=all)throw blocked("Multi-media run has non-repackable jobs; review required");
        var policy=FanpageSchedulePolicy.read(db,w,c);Instant base=ZonedDateTime.now(VN).plusMinutes(21).truncatedTo(ChronoUnit.MINUTES).toInstant();
        Map<UUID,List<Instant>> used=new HashMap<>();
        for(var item:pending){
            var times=used.computeIfAbsent(item.account(),a->occupied(a,base,run));
            Instant slot=FanpageMediaPreparationRules.slots(earliest(item.date(),base),1,policy.intervalMinutes(),policy.maxPostsPerDay(),times).getFirst();times.add(slot);
            if(db.update("UPDATE publishing_jobs SET scheduled_at=? WHERE id=? AND status='PENDING' AND attempt_count=0",slot.atOffset(ZoneOffset.UTC),item.job())!=1)throw blocked("Job changed during repack");
        }
    }
}
