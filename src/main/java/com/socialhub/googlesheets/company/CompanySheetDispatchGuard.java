package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.threads.ThreadsPublishingService;
import com.socialhub.threads.CompanyThreadsRetryPolicy;
import com.socialhub.threads.CompanyThreadsLongText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.*;

/** Scoped permission, source and immutable media checks for the company dispatcher. */
@Component
public class CompanySheetDispatchGuard {
    private com.socialhub.media.selfhost.SelfHostedMedia selfHosted;
    @org.springframework.beans.factory.annotation.Autowired
    void selfHosted(com.socialhub.media.selfhost.SelfHostedMedia media){this.selfHosted=media;}
    public boolean selfHostedConfigured(){return selfHosted!=null && selfHosted.configured();}
    private record ManagedBinding(UUID workspace,String key){}
    private ManagedBinding managedBinding(UUID post,UUID workspace,ThreadsPublishingService.MediaItem item) {
        if(!selfHostedConfigured() || !selfHosted.looksManaged(item.publicUrl()))return null;
        var matches=db.query("""
            SELECT b.workspace_id,b.asset_key
            FROM post_media pm JOIN posts p ON p.id=pm.post_id
            JOIN drive_import_media_bindings b ON b.post_media_id=pm.id AND b.workspace_id=p.workspace_id
            JOIN drive_persistent_media_mapping d ON d.workspace_id=b.workspace_id AND d.asset_key=b.asset_key
            WHERE p.id=? AND p.workspace_id=? AND pm.id=? AND pm.public_url=? AND d.public_url=pm.public_url
              AND b.source_url=pm.source_url AND b.media_type=pm.media_type AND pm.media_type=?
            """,(rs,n)->new ManagedBinding(rs.getObject(1,UUID.class),rs.getString(2)),
                post,workspace,item.id(),item.publicUrl(),item.sourceType());
        if(matches.size()!=1 || !selfHosted.valid(workspace,matches.getFirst().key(),("REEL".equals(item.sourceType())?"VIDEO":item.sourceType()),item.publicUrl()))
            throw conflict("MEDIA_MAPPING_CHANGED");
        return matches.getFirst();
    }
    private record JobScope(UUID post,UUID workspace){}
    private JobScope companyScope(UUID job) {
        var rows=db.query("""
            SELECT p.id,p.workspace_id FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
            JOIN company_sheet_dispatch_jobs m ON m.job_id=j.id
            JOIN company_sheet_sources s ON s.id=m.source_id AND s.workspace_id=p.workspace_id
            WHERE j.id=? AND s.target_platform='THREADS'
            """,(rs,n)->new JobScope(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class)),job);
        if(rows.size()!=1)throw conflict("MEDIA_MAPPING_CHANGED");
        return rows.getFirst();
    }
    public void validateJobMedia(UUID job,List<ThreadsPublishingService.MediaItem> items,boolean allowMixed) {
        if(!selfHostedConfigured()){ThreadsPublishingService.validateMedia(items,allowMixed);return;}
        var scope=companyScope(job);
        ThreadsPublishingService.validateMedia(items,allowMixed,item->managedBinding(scope.post(),scope.workspace(),item)!=null);
    }
    public Map<UUID,String> mediaTickets(UUID job,List<ThreadsPublishingService.MediaItem> items) throws IOException {
        if(!selfHostedConfigured())return Map.of();
        var scope=companyScope(job);
        Map<UUID,String> tickets=new HashMap<>();
        for(var item:items){
            var binding=managedBinding(scope.post(),scope.workspace(),item);
            if(binding!=null) tickets.put(item.id(),selfHosted.ticket(binding.workspace(),binding.key(),("REEL".equals(item.sourceType())?"VIDEO":item.sourceType()),item.publicUrl()));
        }
        return Map.copyOf(tickets);
    }
    private final JdbcTemplate db;
    private final AccessService access;
    private final CompanySheetWritebackGoogle google;
    private final CompanySheetAccountMapping mapping;
    private final boolean enabled;
    private final int cap;
    private final boolean fanpageEnabled;
    private final int fanpageCap;
    private final boolean groupEnabled;
    public CompanySheetDispatchGuard(JdbcTemplate db, AccessService access, CompanySheetWritebackGoogle google, CompanySheetAccountMapping mapping,
        @Value("${app.company-sheet.dispatch.enabled:false}") boolean dispatch,
        @Value("${app.company-sheet.discovery.enabled:false}") boolean discovery,
        @Value("${app.company-sheet.draft-import.enabled:false}") boolean drafts,
        @Value("${app.company-sheet.writeback.enabled:false}") boolean writeback,
        @Value("${app.company-sheet.writeback.worker-enabled:false}") boolean receiptWorker,
        @Value("${app.automation.live.enabled:false}") boolean competingWorker,
        @Value("${app.runtime.role:api}") String role,
        @Value("${app.threads.multi-plan.max-per-24-hours:50}") int cap,
        @Value("${app.company-sheet.fanpage-dispatch.enabled:false}") boolean fanpageDispatch,
        @Value("${app.company-sheet.fanpage-draft.enabled:false}") boolean fanpageDraft,
        @Value("${app.publisher-enabled:false}") boolean publisherEnabled,
        @Value("${app.facebook.sheet-run.allocation-max-posts-per-day:10}") int fanpageCap,
        @Value("${app.company-sheet.group-dispatch.enabled:false}") boolean groupDispatch,
        @Value("${app.company-sheet.group-draft.enabled:false}") boolean groupDraft) {
        this.db=db; this.access=access; this.google=google; this.mapping=mapping;
        this.cap=cap;this.fanpageCap=fanpageCap;
        boolean common=discovery && drafts && writeback && receiptWorker && !competingWorker && "api".equalsIgnoreCase(role);
        this.enabled=dispatch && common && cap>=1 && cap<=100;
        this.fanpageEnabled=fanpageDispatch && fanpageDraft && publisherEnabled && common && fanpageCap>=1 && fanpageCap<=288;
        this.groupEnabled=groupDispatch && groupDraft && common;
    }
    boolean strictThreadsMapping(){return mapping.strict();}
    boolean strictThreadsMapping(UUID workspace){return mapping.strict(workspace);}
    CompanySheetAccountMapping.AccountSource accountSource(UUID workspace){return mapping.accountSource(workspace);}
    boolean sheetMappingRequired(UUID workspace){return mapping.sheetMappingRequired(workspace);}
    List<CompanySheetAccountMapping.PoolAccount> poolAccounts(UUID workspace){return mapping.poolAccounts(workspace);}
    public boolean enabled(){return enabled;}
    public boolean fanpageEnabled(){return fanpageEnabled;}
    public boolean groupEnabled(){return groupEnabled;}
    public boolean enabled(String platform){return "THREADS".equals(platform)?enabled:"FACEBOOK_PAGE".equals(platform)?fanpageEnabled:"FACEBOOK_GROUP".equals(platform)&&groupEnabled;}
    public boolean anyEnabled(){return enabled||fanpageEnabled||groupEnabled;}
    record Row(UUID workspace, UUID source, int number, UUID post, String spreadsheet, int gid,
               String fingerprint, UUID actor, String content,String platform,String topic,String subject) {}
    private record Media(UUID id, String source, String url, String type) {}
    private static final String BASE="""
        SELECT s.workspace_id,s.id,d.source_row_number,d.post_id,s.spreadsheet_id,s.tab_gid,d.fingerprint,
               dis.actor_user_id,p.content,s.target_platform,p.topic,d.subject
        FROM company_sheet_sources s JOIN company_sheet_draft_rows d ON d.source_id=s.id
        JOIN company_sheet_discovery dis ON dis.source_id=s.id
        JOIN company_sheet_dispatch_status live ON live.source_id=s.id AND live.live_enabled AND live.actor_user_id=dis.actor_user_id
        JOIN posts p ON p.id=d.post_id AND p.workspace_id=s.workspace_id
        WHERE s.desired_enabled AND dis.auto_enabled AND d.hold_reason IS NULL
          AND dis.last_scan_at IS NOT NULL AND NOT dis.last_scan_limit_reached AND dis.consecutive_errors=0
          AND NOT EXISTS (SELECT 1 FROM company_sheet_sources other WHERE other.id<>s.id
             AND other.spreadsheet_id=s.spreadsheet_id AND other.tab_gid=s.tab_gid AND other.desired_enabled)
        """;
    private Row row(String suffix,Object... args){
        if(!anyEnabled()) throw conflict("DISPATCH_DISABLED");
        var rows=db.query(BASE+suffix,(rs,n)->new Row(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getInt(3),
          rs.getObject(4,UUID.class),rs.getString(5),rs.getInt(6),rs.getString(7),rs.getObject(8,UUID.class),rs.getString(9),rs.getString(10),rs.getString(11),rs.getString(12)),args);
        if(rows.size()!=1) throw conflict("SOURCE_PAUSED_OR_NOT_READY");
        Row r=rows.getFirst(); if(!enabled(r.platform())) throw conflict("DISPATCH_DISABLED"); access.admin(r.workspace());
        if(!access.userId().equals(r.actor())) throw conflict("SOURCE_AUTH_CHANGED");
        if("THREADS".equals(r.platform()) && !mapping.strict(r.workspace()) && Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM company_sheet_sources s WHERE s.workspace_id=? AND s.id<>?
                AND s.target_platform='THREADS' AND s.desired_enabled)
            """,Boolean.class,r.workspace(),r.source()))) throw conflict("ACCOUNT_MAPPING_REQUIRED_FOR_MULTI_BRAND");
        return r;
    }
    Row draft(UUID source,int number,boolean lock){
        return row(" AND s.id=? AND d.source_row_number=? AND p.status='DRAFT' AND p.approval_status='NOT_SUBMITTED'"
            +" AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id) AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks t WHERE t.post_id=p.id)"
            +(lock?" FOR UPDATE OF s,dis,live,d,p":""),source,number);
    }
    private static final String GROUP_FILTER="""
        AND s.target_platform='FACEBOOK_GROUP' AND EXISTS(
            SELECT 1 FROM company_sheet_group_tasks m JOIN group_publishing_tasks t ON t.id=m.task_id
            JOIN group_unipile_task_accounts a ON a.task_id=t.id AND a.workspace_id=s.workspace_id
            WHERE m.task_id=? AND m.source_id=s.id AND m.source_row_number=d.source_row_number
              AND t.post_id=p.id AND t.facebook_group_id=s.facebook_group_id AND t.status IN ('READY','PROCESSING')
              AND p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED')
              AND NOT EXISTS(SELECT 1 FROM publishing_jobs j WHERE j.post_id=p.id)
              AND NOT EXISTS(SELECT 1 FROM group_publishing_tasks other WHERE other.post_id=p.id AND other.id<>t.id)
              AND t.published_at IS NULL AND t.published_url IS NULL
              AND m.media_snapshot=coalesce((SELECT string_agg(pm.id::text||':'||pm.media_type||':'||pm.public_url,chr(10) ORDER BY pm.display_order,pm.id)
                   FROM post_media pm WHERE pm.post_id=p.id),'') )
        """;
    public void lockGroupTask(UUID task){row(GROUP_FILTER+" FOR UPDATE OF s,dis,live,d,p",task);}
    public void verifyGroupTask(UUID task){
        Row r=row(GROUP_FILTER,task);verifySource(r);
        if(!row(GROUP_FILTER,task).equals(r))throw conflict("CLAIM_SCOPE_CHANGED");
    }
    private static final String JOB_FILTER="""
        AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m JOIN publishing_jobs j ON j.id=m.job_id
            JOIN social_accounts a ON a.id=j.social_account_id
            WHERE m.job_id=? AND m.source_id=s.id AND m.source_row_number=d.source_row_number
              AND j.post_id=p.id AND a.workspace_id=s.workspace_id AND a.platform=s.target_platform AND a.status='CONNECTED'
              AND ((a.platform='THREADS' AND a.token_expires_at>now()
                AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                  AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))) OR (a.platform='FACEBOOK_PAGE'
                AND j.facebook_connection_id IS NOT NULL AND EXISTS(SELECT 1 FROM facebook_page_connections fc
                   WHERE fc.id=j.facebook_connection_id AND fc.social_account_id=a.id AND fc.status='CONNECTED'
                   AND nullif(btrim(fc.access_token_encrypted),'') IS NOT NULL AND (fc.token_expires_at IS NULL OR fc.token_expires_at>now())
                   AND NOT EXISTS(SELECT 1 FROM facebook_authorized_identities fi WHERE fi.workspace_id=a.workspace_id
                     AND fi.facebook_user_id=fc.facebook_user_id AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR fi.token_expires_at<=now()))))) AND p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED')
              AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id AND other.id<>j.id)
              AND NOT EXISTS(SELECT 1 FROM campaign_jobs c WHERE c.publishing_job_id=j.id)
              AND NOT EXISTS(SELECT 1 FROM facebook_bulk_run_jobs b WHERE b.publishing_job_id=j.id)
              AND ((j.status='PENDING' AND j.attempt_count=0) OR (j.status='PROCESSING' AND j.attempt_count=1)
                OR (a.platform='THREADS' AND (""" + CompanyThreadsRetryPolicy.GUARD + ")) OR (a.platform='THREADS' AND (" + CompanyThreadsLongText.GUARD + """
                    ))
                OR (a.platform='THREADS'
                    AND ((j.status='PENDING' AND j.attempt_count BETWEEN 1 AND 2)
                      OR (j.status='PROCESSING' AND j.attempt_count BETWEEN 2 AND 3))
                    AND NOT EXISTS(SELECT 1 FROM post_media pm WHERE pm.post_id=p.id AND pm.media_type IS DISTINCT FROM 'IMAGE')
                    AND NOT EXISTS(SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id AND pa.status='SUCCESS')
                    AND EXISTS(SELECT 1 FROM publishing_reviews r JOIN publishing_attempts pa
                      ON pa.publishing_job_id=r.publishing_job_id AND pa.attempt_number=r.attempt_number
                      WHERE r.publishing_job_id=j.id
                        AND r.attempt_number=CASE WHEN j.status='PENDING' THEN j.attempt_count ELSE j.attempt_count-1 END
                        AND r.decision='CONFIRM_NOT_PUBLISHED' AND nullif(btrim(r.evidence),'') IS NOT NULL
                        AND nullif(btrim(r.note),'') IS NOT NULL AND r.external_post_id IS NULL AND r.published_url IS NULL
                        AND pa.status IN ('UNKNOWN','FAILED') AND pa.finished_at IS NOT NULL AND r.created_at>=pa.finished_at)))
              AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
              AND m.media_snapshot=coalesce((SELECT string_agg(pm.id::text||':'||pm.media_type||':'||pm.public_url,chr(10) ORDER BY pm.display_order,pm.id)
                   FROM post_media pm WHERE pm.post_id=p.id),'') )
        """;
    /** In the publisher claim transaction; Pause serializes with claim. */
    public void lockForClaim(UUID job){
        var brand=CompanySheetPublishCooldown.lockForJob(db,job);
        Row locked=row(" AND s.target_platform='THREADS'"+JOB_FILTER+" FOR UPDATE OF s,dis,live,d,p",job);
        CompanySheetBrandAccounts.requireJob(db,locked.source(),job);
        if(!CompanySheetPublishCooldown.sameBrand(db,locked.source(),brand))throw conflict("SOURCE_CHANGED");
        if(CompanySheetPublishCooldown.sharedBrandBusy(db,locked.source())
                || CompanySheetPublishCooldown.nextDue(db,locked.source())!=null)
            throw conflict("WAIT_BRAND_COOLDOWN");
    }
    public void lockForFanpageClaim(UUID job){row(" AND s.target_platform='FACEBOOK_PAGE'"+JOB_FILTER+" FOR UPDATE OF s,dis,live,d,p",job);}
    public void verifyFanpageJob(UUID job){verifySource(row(" AND s.target_platform='FACEBOOK_PAGE'"+JOB_FILTER,job));}
    public void verifyClaimedFanpageJob(UUID job,String content,String media,UUID binding,String page){
        Row r=row(" AND s.target_platform='FACEBOOK_PAGE'"+JOB_FILTER,job);
        if(!r.content().equals(content)||!verifySource(r).equals(media))throw conflict("CLAIM_SNAPSHOT_CHANGED");
        if(!row(" AND s.target_platform='FACEBOOK_PAGE'"+JOB_FILTER,job).equals(r))throw conflict("CLAIM_SCOPE_CHANGED");
        if(binding==null || !Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
              WHERE j.id=? AND j.status='PROCESSING' AND j.attempt_count=1 AND j.facebook_connection_id=?
              AND a.workspace_id=? AND a.external_account_id=? AND a.platform='FACEBOOK_PAGE')
            """,Boolean.class,job,binding,r.workspace(),page)))throw conflict("CLAIM_ACCOUNT_CHANGED");
    }
    /** Re-read actual tab before any external publishing request. No DB locks held here. */
    public void verifyJob(UUID job){
        Row r=row(" AND s.target_platform='THREADS'"+JOB_FILTER,job);
        var verified=verifyThreadsJobSource(r);
        requireJobTarget(job,r,verified.targetExternalId());
    }
    public String verifyClaimedJob(UUID job,String expectedContent,String expectedTopic,String expectedMedia,String claimedExternalId){
        Row r=row(" AND s.target_platform='THREADS'"+JOB_FILTER,job);
        var verified=verifyThreadsJobSource(r);
        if(!r.content().equals(expectedContent) || !Objects.equals(r.topic(),expectedTopic) || !verified.media().equals(expectedMedia)) throw conflict("CLAIM_SNAPSHOT_CHANGED");
        if(verified.targetExternalId()!=null && !verified.targetExternalId().equals(claimedExternalId)) throw conflict("CLAIM_ACCOUNT_CHANGED");
        // For the explicitly approved Workspace pool, the actual claimed identity must
        // still match the persisted job; never substitute a different account on retry.
        String target=verified.targetExternalId();
        if(accountSource(r.workspace())==CompanySheetAccountMapping.AccountSource.WORKSPACE_POOL){
            if(claimedExternalId==null || claimedExternalId.isBlank()) throw conflict("CLAIM_ACCOUNT_CHANGED");
            target=claimedExternalId;
        }
        requireJobTarget(job,r,target);
        // Recheck persisted permission and exact job/media after the external read.
        if(!row(" AND s.target_platform='THREADS'"+JOB_FILTER,job).equals(r)) throw conflict("CLAIM_SCOPE_CHANGED");
        // A pre-migration draft has NULL (not yet captured). Only an approved,
        // claimed job matching the live fingerprint/content/media may fill it.
        if(r.subject()==null){
            int updated=db.update("""
                UPDATE company_sheet_draft_rows d SET subject=?
                WHERE d.source_id=? AND d.source_row_number=? AND d.post_id=? AND d.fingerprint=?
                  AND d.subject IS NULL AND EXISTS(
                    SELECT 1 FROM company_sheet_dispatch_jobs m JOIN publishing_jobs j ON j.id=m.job_id
                    WHERE m.source_id=d.source_id AND m.source_row_number=d.source_row_number
                      AND j.id=? AND j.post_id=d.post_id AND j.status='PROCESSING')
                """,verified.subject(),r.source(),r.number(),r.post(),r.fingerprint(),job);
            if(updated!=1) throw conflict("CLAIM_SUBJECT_CHANGED");
            return verified.subject();
        }
        return r.subject();
    }
    private VerifiedSource verifyThreadsJobSource(Row r) {
        try {
            return verifySourceTarget(r,false,ignored -> {},true)
                .orElseThrow(() -> conflict("SOURCE_CHANGED_OR_INVALID"));
        } catch (ApiException e) {
            // Local read-budget refusals (503) are not authorization failures.
            // Keep the sanitized machine reason; never retry 401/403 or content mismatches.
            if (e.status == HttpStatus.SERVICE_UNAVAILABLE)
                throw conflict("GOOGLE_READ_DEFERRED");
            throw e;
        }
    }

    private void requireJobTarget(UUID job,Row r,String target) {
        CompanySheetBrandAccounts.requireJob(db,r.source(),job);
        if(target==null) return; // legacy single-brand mode remains unchanged
        if(!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
              WHERE j.id=? AND j.post_id=? AND a.workspace_id=? AND a.platform='THREADS' AND a.external_account_id=?
                AND a.status='CONNECTED' AND a.token_expires_at>now() AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL)
            """,Boolean.class,job,r.post(),r.workspace(),target))) throw conflict("CLAIM_ACCOUNT_CHANGED");
    }
    // Fresh, quota-budgeted approval and exact target grid. This is a read only;
    // the caller must still re-lock the unclaimed draft before modifying it.
    static final class DraftRefreshRequired extends ApiException {
        DraftRefreshRequired(){super(HttpStatus.CONFLICT,"SOURCE_CHANGED_OR_INVALID");}
    }
    record RefreshCandidate(CompanySheetRows.Row row, String pageId, String accountKey) {}
    RefreshCandidate readRefreshCandidate(Row draft) {
        if (!"THREADS".equals(draft.platform())) throw conflict("SOURCE_CHANGED_OR_INVALID");
        try {
            var grid=google.readReceipt(draft.workspace(),draft.spreadsheet(),draft.gid(),draft.number(),google.token(draft.workspace()));
            CompanySheetRows.validateHeader(grid.header());
            var row=CompanySheetRows.parse(draft.number(),grid.row(),true);
            if (grid.unsafePublishResultFormula() || row.reason()!=CompanySheetRows.Reason.ELIGIBLE
                    || !CompanySheetDraftRefreshRules.changed(draft,row)
                    || !CompanySheetDraftRefreshRules.valid(row))
                throw conflict("SOURCE_CHANGED_OR_INVALID");
            return new RefreshCandidate(row,grid.row().get(8),grid.row().get(9));
        } catch(InterruptedException ex){Thread.currentThread().interrupt();throw conflict("GOOGLE_INTERRUPTED");}
        catch(IOException ex){throw conflict("GOOGLE_UNAVAILABLE");}
        catch(IllegalArgumentException ex){throw conflict("SOURCE_OR_MEDIA_INVALID");}
    }
    record VerifiedSource(String media,String targetExternalId,String subject) {}
    String verifySource(Row r){return verifySourceTarget(r).media();}
    VerifiedSource verifySourceTarget(Row r){
        return verifySourceTarget(r,false, ignored -> {}).orElseThrow(() -> conflict("SOURCE_CHANGED_OR_INVALID"));
    }
    // Only the unclaimed DRAFT dispatcher may skip a non-publishable Sheet row.
    Optional<VerifiedSource> verifyDraftSourceTarget(Row r){
        return verifyDraftSourceTarget(r, ignored -> {});
    }
    Optional<VerifiedSource> verifyDraftSourceTarget(Row r, java.util.function.Consumer<CompanySheetCompletedDraftRules.Decision> result){
        return verifySourceTarget(r,true,result);
    }
    // Manual cancellation recovery uses the same live content/account checks,
    // with the shared read budget. No claim or publish is performed here.
    void verifyCancelledRetry(Row r,UUID job,String snapshot){
        var verified=verifySourceTarget(r,false,ignored -> {},true)
                .orElseThrow(() -> conflict("SOURCE_CHANGED_OR_INVALID"));
        if(!Objects.equals(snapshot,verified.media())) throw conflict("MEDIA_CHANGED");
        requireJobTarget(job,r,verified.targetExternalId());
    }
    private Optional<VerifiedSource> verifySourceTarget(Row r,boolean allowCompletedDraft, java.util.function.Consumer<CompanySheetCompletedDraftRules.Decision> result){
        return verifySourceTarget(r,allowCompletedDraft,result,false);
    }
    private Optional<VerifiedSource> verifySourceTarget(Row r,boolean allowCompletedDraft, java.util.function.Consumer<CompanySheetCompletedDraftRules.Decision> result,boolean budgeted){
        try {
            var token=google.token(r.workspace());
            var grid=budgeted?google.readReceipt(r.workspace(),r.spreadsheet(),r.gid(),r.number(),token):
                    google.read(r.spreadsheet(),r.gid(),r.number(),token);
            CompanySheetRows.validateHeader(grid.header());
            var source=CompanySheetRows.parse(r.number(),grid.row(),"THREADS".equals(r.platform()));
            if(allowCompletedDraft && "THREADS".equals(r.platform())
                    && CompanySheetCompletedDraftRules.skipWithoutPublishing(source.reason())){
                if(source.reason()==CompanySheetRows.Reason.COMPLETED){
                    var completion=CompanySheetCompletedDraftRules.check(r.number(),r.fingerprint(),r.content(),grid.row(),
                            grid.unsafePublishResultFormula(),grid.timeReady(),
                            grid.timeMode()==CompanySheetWritebackGrid.TimeMode.COMPANY_FORMULA);
                    result.accept(completion);
                    if(completion!=CompanySheetCompletedDraftRules.Decision.SKIP)
                        org.slf4j.LoggerFactory.getLogger(getClass()).info(
                            "Company Sheet completed DRAFT requires review source={} row={} reason={} action=SKIP_NO_PUBLISH",
                            r.source(),r.number(),completion);
                }
                org.slf4j.LoggerFactory.getLogger(getClass()).info(
                    "Company Sheet non-publishable DRAFT source={} row={} reason={} action=SKIP_NO_PUBLISH",
                    r.source(),r.number(),source.reason());
                // No approval to publish this row. This is not a verified
                // receipt: do not change DB, G/L/M, or any existing job.
                return Optional.empty();
            }
            if("THREADS".equals(r.platform()) && source.reason()==CompanySheetRows.Reason.NOT_APPROVED) throw conflict("SOURCE_NOT_APPROVED");
            boolean eligible=source.reason()==CompanySheetRows.Reason.ELIGIBLE;
            boolean fingerprintMatches=CompanySheetDraftRules.matchesFingerprint(source,r.fingerprint(),"THREADS".equals(r.platform()));
            boolean contentMatches=r.content().equals(source.content());
            if (allowCompletedDraft && "THREADS".equals(r.platform())
                    && CompanySheetDraftRefreshRules.canRefresh(r,source,grid.unsafePublishResultFormula()))
                throw new DraftRefreshRequired();
            if("THREADS".equals(r.platform()) && !Objects.toString(r.topic(),"").strip().equals(source.topic()))
                throw conflict("SOURCE_TOPIC_CHANGED");
            if("THREADS".equals(r.platform()) && source.topic().isBlank()
                    && r.subject()!=null && !r.subject().equals(source.subject()))
                throw conflict("SOURCE_SUBJECT_CHANGED");
            boolean unsafeFormula=grid.unsafePublishResultFormula();
            // Empty captions are valid only when the live row is an eligible Threads
            // media post. The fingerprint and exact stored media checks still apply.
            boolean tooLong="THREADS".equals(r.platform()) && !r.content().isEmpty()
                    && !CompanyThreadsLongText.supported(r.content());
            if(!eligible || !fingerprintMatches || !contentMatches || unsafeFormula || tooLong){
                if("THREADS".equals(r.platform())) org.slf4j.LoggerFactory.getLogger(getClass()).info(
                    "Company Sheet source check rejected source={} row={} reason={} fingerprintMatches={} contentMatches={} unsafeFormula={} tooLong={}",
                    r.source(),r.number(),source.reason(),fingerprintMatches,contentMatches,unsafeFormula,tooLong);
                throw conflict("SOURCE_CHANGED_OR_INVALID");
            }
            var stored=db.query("SELECT id,source_url,public_url,media_type FROM post_media WHERE post_id=? ORDER BY display_order,id",
                (rs,n)->new Media(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4)),r.post());
            if ("FACEBOOK_GROUP".equals(r.platform()) && !CompanySheetDraftRules.supportedGroupMedia(source))
                throw conflict("UNSUPPORTED_GROUP_MEDIA");
            if (!CompanySheetDraftRules.matchesStoredMedia(source, stored.stream().map(Media::source).toList(),
                    stored.stream().map(Media::type).toList())) throw conflict("MEDIA_CHANGED");
            var media=stored.stream().map(m->new ThreadsPublishingService.MediaItem(m.id(),m.url(),m.type())).toList();
            ThreadsPublishingService.validateMedia(media,"THREADS".equals(r.platform()) && "MIXED_CAROUSEL".equals(source.mediaType()),
                    item->"THREADS".equals(r.platform()) && managedBinding(r.post(),r.workspace(),item)!=null);
            if ("FACEBOOK_PAGE".equals(r.platform()) && media.size()>10) throw conflict("MEDIA_CHANGED");
            // Text has no media or Drive receipts; exact empty snapshot was checked above.
            if(!media.isEmpty() && !Boolean.TRUE.equals(db.queryForObject("SELECT public.drive_media_sheet_matches(?,string_to_array(?,chr(10)))",Boolean.class,r.post(),CompanySheetDraftRules.mediaCell(source))))
                throw conflict("MEDIA_MAPPING_CHANGED");
            String target="THREADS".equals(r.platform()) && mapping.sheetMappingRequired(r.workspace())
                    ?mapping.requireTarget(r.workspace(),r.spreadsheet(),r.gid(),grid.row()):null;
            return Optional.of(new VerifiedSource(ThreadsPublishingService.mediaSnapshot(media),target,source.subject()));
        } catch(InterruptedException ex){Thread.currentThread().interrupt();throw conflict("GOOGLE_INTERRUPTED");}
        catch(IOException ex){throw conflict("GOOGLE_UNAVAILABLE");}
        catch(IllegalArgumentException ex){throw conflict("SOURCE_OR_MEDIA_INVALID");}
    }
    /** Must be called AFTER existing PublishingClaimGuard acquires the actual-identity lock. */
    public void checkLocalClaim(UUID job){
        boolean ok=Boolean.TRUE.equals(db.queryForObject("""
            WITH identity AS (SELECT a.external_account_id FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id WHERE j.id=? AND a.platform='THREADS'),
            js AS (SELECT j.id,j.status,j.published_at,j.attempt_count FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
                JOIN identity i ON i.external_account_id=a.external_account_id WHERE a.platform='THREADS'),
            attempts AS (SELECT pa.publishing_job_id,pa.started_at FROM publishing_attempts pa JOIN js ON js.id=pa.publishing_job_id
                         WHERE pa.started_at>clock_timestamp()-interval '24 hours'),
            usage AS (SELECT started_at AS used_at FROM attempts UNION ALL SELECT published_at FROM js WHERE status='PUBLISHED'
                AND published_at>clock_timestamp()-interval '24 hours' AND NOT EXISTS (SELECT 1 FROM attempts a WHERE a.publishing_job_id=js.id))
            SELECT count(*)<? AND NOT coalesce(bool_or(used_at>clock_timestamp()-interval '5 minutes'),false)
              AND NOT EXISTS (SELECT 1 FROM js WHERE id<>? AND status IN ('PENDING','PROCESSING','RETRY','NEEDS_REVIEW')
                AND NOT (status='PENDING' AND attempt_count=0 AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m WHERE m.job_id=js.id)))
              AND NOT EXISTS (SELECT 1 FROM social_accounts a JOIN threads_sheet_auto_runs r ON r.account_id=a.id
                JOIN identity i ON i.external_account_id=a.external_account_id
                WHERE a.platform='THREADS' AND r.state IN ('QUEUED','PREPARING','RUNNING')) FROM usage
            """,Boolean.class,job,cap,job));
        if(!ok) throw conflict("LOCAL_QUOTA_OR_COOLDOWN");
        if(selfHostedConfigured()){
            var items=db.query("""
                SELECT pm.id,pm.public_url,pm.media_type FROM post_media pm
                JOIN publishing_jobs j ON j.post_id=pm.post_id WHERE j.id=? ORDER BY pm.display_order,pm.id
                """,(rs,n)->new ThreadsPublishingService.MediaItem(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3)),job);
            // SQL mapping alone never grants access; recheck cryptographic receipt inside claim.
            validateJobMedia(job,items,true);
        }
    }
    public void checkFanpageLocalClaim(UUID job){
        boolean ok=Boolean.TRUE.equals(db.queryForObject("""
            WITH identity AS (SELECT a.external_account_id FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
                WHERE j.id=? AND a.platform='FACEBOOK_PAGE'),
            js AS (SELECT j.id,j.status,j.published_at FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
                JOIN identity i ON i.external_account_id=a.external_account_id WHERE a.platform='FACEBOOK_PAGE'),
            attempts AS (SELECT pa.publishing_job_id,pa.started_at FROM publishing_attempts pa JOIN js ON js.id=pa.publishing_job_id
                WHERE pa.started_at>clock_timestamp()-interval '24 hours'),
            usage AS (SELECT started_at AS used_at FROM attempts UNION ALL SELECT published_at FROM js WHERE status='PUBLISHED'
              AND published_at>clock_timestamp()-interval '24 hours' AND NOT EXISTS(SELECT 1 FROM attempts a WHERE a.publishing_job_id=js.id))
            SELECT count(*)<? AND NOT coalesce(bool_or(used_at>clock_timestamp()-interval '5 minutes'),false)
              AND NOT EXISTS(SELECT 1 FROM js WHERE id<>? AND status IN ('PROCESSING','NEEDS_REVIEW')) FROM usage
            """,Boolean.class,job,fanpageCap,job));
        if(!ok) throw conflict("LOCAL_QUOTA_OR_COOLDOWN");
    }
    static ApiException conflict(String state){return new ApiException(HttpStatus.CONFLICT,state);}
}
