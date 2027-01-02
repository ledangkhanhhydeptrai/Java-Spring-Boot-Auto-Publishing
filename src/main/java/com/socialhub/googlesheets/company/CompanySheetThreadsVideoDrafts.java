package com.socialhub.googlesheets.company;

import com.socialhub.media.service.implement.ThreadsVideoNormalizer;
import com.socialhub.media.service.implement.ThreadsVideoProfile;
import com.socialhub.threads.ThreadsPublishingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** One approved Sheet row at a time. No existing job, attempt, published post, or original receipt is rewritten. */
@Component
final class CompanySheetThreadsVideoDrafts {
    private final JdbcTemplate db;
    private final ThreadsVideoNormalizer normalizer;
    private final com.socialhub.media.drive.DriveMediaCenterService drive;

    CompanySheetThreadsVideoDrafts(JdbcTemplate db, ThreadsVideoNormalizer normalizer, com.socialhub.media.drive.DriveMediaCenterService drive) {
        this.db=db;
        this.normalizer=normalizer;
        this.drive=drive;
    }

    record Media(UUID id, String type, String url, String source, UUID bindingWorkspace,
                 String bindingSource, String bindingType, String key, String mappedUrl) {}
    record Change(Media old, String key, String url, boolean local, boolean managed, boolean revisionRecovery) {}
    record Plan(List<Media> before, List<Change> changes, boolean recoveryVerified) {
        boolean revisionRecovery(){return changes.stream().anyMatch(Change::revisionRecovery);}
    }

    private List<Media> media(UUID post, boolean lock) {
        return db.query("""
            SELECT pm.id,pm.media_type,pm.public_url,pm.source_url,b.workspace_id,b.source_url,b.media_type,
                   b.asset_key,m.public_url
            FROM post_media pm
            LEFT JOIN drive_import_media_bindings b ON b.post_media_id=pm.id
            LEFT JOIN drive_persistent_media_mapping m ON m.workspace_id=b.workspace_id AND m.asset_key=b.asset_key
            WHERE pm.post_id=? ORDER BY pm.display_order,pm.id
            """+(lock?" FOR UPDATE OF pm":""),(rs,n)->new Media(rs.getObject(1,UUID.class),rs.getString(2),
                rs.getString(3),rs.getString(4),rs.getObject(5,UUID.class),rs.getString(6),rs.getString(7),
                rs.getString(8),rs.getString(9)),post);
    }

    private static String snapshot(List<Media> media) {
        return ThreadsPublishingService.mediaSnapshot(media.stream()
                .map(m->new ThreadsPublishingService.MediaItem(m.id(),m.url(),m.type())).toList());
    }

    /** Run CDN checks outside the job creation transaction. Only exact owned Drive receipts qualify. */
    Plan prepare(CompanySheetDispatchGuard.Row draft, String verifiedSnapshot) {
        if (!"THREADS".equals(draft.platform())) throw CompanySheetDispatchGuard.conflict("VIDEO_MAPPING_INVALID");
        var before=media(draft.post(),false);
        if (!snapshot(before).equals(verifiedSnapshot)) throw CompanySheetDispatchGuard.conflict("MEDIA_CHANGED");
        List<Change> changes=new ArrayList<>();
        boolean migrate=drive.selfHostedThreadsWritesEnabled();
        for (var m:before) {
            boolean video="VIDEO".equals(m.type()) || "REEL".equals(m.type());
            if (!video && !(migrate && "IMAGE".equals(m.type()))) continue;
            if (m.key()==null) continue; // Direct CDN links have no verified original Drive revision.
            if (!draft.workspace().equals(m.bindingWorkspace()) || !Objects.equals(m.source(),m.bindingSource())
                    || !Objects.equals(m.type(),m.bindingType()) || !Objects.equals(m.url(),m.mappedUrl()))
                throw CompanySheetDispatchGuard.conflict("VIDEO_MAPPING_INVALID");
            if(migrate){
                if(drive.validSelfHostedReceipt(draft.workspace(),m.key(),m.type(),m.url())) continue;
                try {
                    var prepared=drive.prepareExistingSelfHostedMedia(draft.workspace(),m.source(),m.key(),m.type());
                    changes.add(new Change(m,prepared.key(),prepared.url(),false,true,false));
                } catch(com.socialhub.media.drive.DriveMediaCenterService.LegacyVideoRevisionMismatch mismatch) {
                    if(!"VIDEO".equals(m.type()))throw mismatch;
                    org.slf4j.LoggerFactory.getLogger(getClass()).info(
                            "Company Sheet approved video revision recovery source={} row={}",draft.source(),draft.number());
                    var prepared=drive.prepareApprovedCurrentSelfHostedVideo(draft.workspace(),m.source(),m.key(),m.url());
                    changes.add(new Change(m,prepared.key(),prepared.url(),false,true,true));
                }
                continue;
            }
            if(drive.localThreadsVideoEnabled()){
                if(drive.validLocalVideoReceipt(draft.workspace(),m.key(),m.url())) continue;
                var prepared=drive.prepareExistingLocalVideo(draft.workspace(),m.source(),m.key());
                changes.add(new Change(m,prepared.key(),prepared.url(),true,false,false));
                continue;
            }
            // Also validate a previously operator-normalized URL; no second transform/key is needed.
            String ready=normalizer.ready(m.key(),m.url());
            if (ready.equals(m.url())) continue;
            if (normalizer.normalized(m.key(),m.url())) throw CompanySheetDispatchGuard.conflict("VIDEO_MAPPING_INVALID");
            changes.add(new Change(m,ThreadsVideoProfile.variantKey(m.key()),ready,false,false,false));
        }
        return new Plan(List.copyOf(before),List.copyOf(changes),false);
    }

    Plan verifyRecoveredRevisions(CompanySheetDispatchGuard.Row draft,Plan plan) {
        for(var c:plan.changes())if(c.revisionRecovery())
            drive.verifyApprovedCurrentSelfHostedVideo(draft.workspace(),c.old().source(),c.old().key(),c.key(),c.url());
        return new Plan(plan.before(),plan.changes(),true);
    }

    /** Caller holds the existing authorized source + unclaimed DRAFT post locks and transaction.
     * Revalidate all media and exact old receipts before changing anything. */
    String apply(CompanySheetDispatchGuard.Row draft, Plan plan) {
        if (plan.revisionRecovery() && !plan.recoveryVerified())
            throw CompanySheetDispatchGuard.conflict("MEDIA_MAPPING_CHANGED");
        if (!"THREADS".equals(draft.platform()) || !media(draft.post(),true).equals(plan.before()))
            throw CompanySheetDispatchGuard.conflict("MEDIA_CHANGED");
        for (var c:plan.changes()) {
            var old=c.old();
            boolean valid=c.managed()?drive.selfHostedThreadsWritesEnabled()
                    && drive.validSelfHostedReceipt(draft.workspace(),c.key(),old.type(),c.url())
                    : c.local()?drive.validLocalVideoReceipt(draft.workspace(),c.key(),c.url())
                    : normalizer.matchesVariant(old.key(),c.url());
            if (!valid)
                throw CompanySheetDispatchGuard.conflict("VIDEO_MAPPING_INVALID");
        }
        for (var c:plan.changes()) {
            var old=c.old();
            db.update("""
                INSERT INTO drive_persistent_media_mapping(workspace_id,asset_key,public_url)
                VALUES (?,?,?) ON CONFLICT (workspace_id,asset_key) DO NOTHING
                """,draft.workspace(),c.key(),c.url());
            if (!c.url().equals(db.queryForObject("""
                SELECT public_url FROM drive_persistent_media_mapping WHERE workspace_id=? AND asset_key=?
                """,String.class,draft.workspace(),c.key())))
                throw CompanySheetDispatchGuard.conflict("MEDIA_MAPPING_CHANGED");
            if (db.update("""
                UPDATE drive_import_media_bindings SET asset_key=?
                WHERE post_media_id=? AND workspace_id=? AND asset_key=? AND source_url=? AND media_type=?
                """,c.key(),old.id(),draft.workspace(),old.key(),old.bindingSource(),old.bindingType())!=1
                    || db.update("""
                UPDATE post_media SET public_url=?
                WHERE id=? AND post_id=? AND public_url=? AND source_url=? AND media_type=?
                """,c.url(),old.id(),draft.post(),old.url(),old.source(),old.type())!=1)
                throw CompanySheetDispatchGuard.conflict("MEDIA_MAPPING_CHANGED");
        }
        // Includes the exact new delivery URL, created atomically with the job's immutable media snapshot.
        var expected=new ArrayList<ThreadsPublishingService.MediaItem>();
        for(var old:plan.before()){
            var replacement=plan.changes().stream().filter(c->c.old().id().equals(old.id())).findFirst();
            expected.add(new ThreadsPublishingService.MediaItem(old.id(),replacement.isPresent()?replacement.get().url():old.url(),old.type()));
        }
        String result=snapshot(media(draft.post(),false));
        if(!result.equals(ThreadsPublishingService.mediaSnapshot(expected)))
            throw CompanySheetDispatchGuard.conflict("MEDIA_MAPPING_CHANGED");
        return result;
    }
}
