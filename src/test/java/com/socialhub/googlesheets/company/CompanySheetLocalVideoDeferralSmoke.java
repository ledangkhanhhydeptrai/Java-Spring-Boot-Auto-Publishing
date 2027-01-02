package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.media.drive.DriveMediaCenterService;
import com.socialhub.media.drive.DriveMediaRetryReason;
import com.socialhub.media.service.implement.ThreadsVideoNormalizer;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.lang.reflect.Field;

/** Real discovery/media batch code, deterministic fake provider and database boundary.
 * No database writes, network, publisher or company data. */
public final class CompanySheetLocalVideoDeferralSmoke {
    private static int checks;
    private static void check(boolean condition,String message) {
        if(!condition) throw new AssertionError(message);
        checks++;
    }
    private static final String VIDEO="https://drive.google.com/file/d/videoFile001/view";
    private static final String IMAGE="https://drive.google.com/file/d/imageFile001/view";
    private static final String EXTRA="https://drive.google.com/file/d/imageFile002/view";
    private static final UUID WORKSPACE=UUID.randomUUID(), SOURCE=UUID.randomUUID(),
        ACTOR=UUID.randomUUID(), CLAIM=UUID.randomUUID();
    private static final class Access extends AccessService {
        Access(){super(null,null);}
        @Override public void admin(UUID workspace){check(workspace.equals(WORKSPACE),"wrong workspace");}
        @Override public UUID userId(){return ACTOR;}
    }
    private static final class Db extends JdbcTemplate {
        boolean allowed=true, enoughLease=true;
        String lastUpdate;
        @Override public <T> T queryForObject(String sql,Class<T> type,Object... args) {
            if(sql.contains("d.next_row<?")) {
                check(Arrays.equals(args,new Object[]{SOURCE,WORKSPACE,ACTOR,4}),"wrong ordered scope");
                return type.cast(false); // no durable exact-row target yet
            }
            if(sql.contains("interval '12 minutes'")){
                check(Arrays.equals(args,new Object[]{SOURCE,CLAIM}),"remaining lease scope");
                return type.cast(enoughLease);
            }
            check(sql.contains("d.lease_token=?") && sql.contains("d.lease_until>now()"),"claim guard missing");
            check(Arrays.equals(args,new Object[]{WORKSPACE,SOURCE,ACTOR,CLAIM}),"wrong claim");
            return type.cast(allowed);
        }
        @Override public int update(String sql,Object... args){lastUpdate=sql;return 0;}
    }
    private static final class Media extends DriveMediaCenterService {
        final List<String> restore=new ArrayList<>(),convert=new ArrayList<>();
        final Map<String,ApiException> failures=new HashMap<>();
        final Set<String> needsUpload=new HashSet<>();
        Media(Access access) throws Exception {
            super(null,null,access,null,null,null,null);
            for(String name:List.of("enabled","persistentMappingEnabled","persistentThreadsImportEnabled")){
                Field f=DriveMediaCenterService.class.getDeclaredField(name);
                f.setAccessible(true);f.setBoolean(this,true);
            }
        }
        private Result result(String url,boolean mapped) {
            String type=url.equals(VIDEO)?"VIDEO":"IMAGE";
            return new Result(true,"a".repeat(64),100,List.of(
                new Item("testFile000001","test",type,100,"1",mapped?"https://res.cloudinary.com/test/"+type.toLowerCase(Locale.ROOT)+"/upload/test.mp4":null,"PLANNED")),List.of());
        }
        @Override public Result restoreCompanyMedia(UUID w,Request req,String platform) {
            check(WORKSPACE.equals(w),"wrong provider workspace");
            restore.add(req.first());return result(req.first(),!needsUpload.contains(req.first()));
        }
        @Override public Result convertCompanyMedia(UUID w,Request req,String platform) {
            convert.add(req.first());
            if(failures.containsKey(req.first()))throw failures.get(req.first());
            return result(req.first(),true);
        }
    }
    private static CompanySheetRows.Row row(int n,CompanySheetRows.Media... media) {
        return new CompanySheetRows.Row(n,CompanySheetRows.Reason.ELIGIBLE,"content "+n,"topic","VIDEO",
                List.of(media),"Đăng",true,false,"fingerprint-"+n,"");
    }
    private static CompanySheetRows.Media image(String url){return new CompanySheetRows.Media("P",url,"IMAGE");}
    private static CompanySheetRows.Media video(){return new CompanySheetRows.Media("O",VIDEO,"VIDEO");}

    public static void main(String[] args) throws Exception {
        var access=new Access(); var db=new Db(); var media=new Media(access);
        var tx=new DataSourceTransactionManager();
        var drafts=new CompanySheetDraftService(db,access,null,null,media,tx,null,true,true,true);
        media.needsUpload.add(VIDEO);
        media.failures.put(VIDEO,new DriveMediaCenterService.LocalVideoDeferred(DriveMediaCenterService.LocalVideoDeferred.Reason.ENCODE));
        var rows=List.of(row(33,image(IMAGE)),row(34,image(EXTRA),video()),row(35,image(IMAGE)),row(36,video()),row(37));
        var batch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,rows,true,"THREADS");
        check(batch.readyRows().equals(Set.of(33,35,37)),"only complete rows may pass");
        check(batch.localVideoDeferredRows()==2 && batch.invalidRows()==0,"typed failure must not be marked invalid");
        check(batch.resumeRow()==null && !batch.uploadRetry(),"advance to next page, not failing row");
        check(media.convert.equals(List.of(VIDEO,VIDEO)),"failed shared video never cached as ready");
        // Full-cycle rediscovery retries the row with fresh approval and revision checks.
        media.failures.clear();
        var recovered=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(rows.get(1),rows.get(3)),true);
        check(recovered.readyRows().equals(Set.of(34,36)) && recovered.localVideoDeferredRows()==0,"recovery");
        // An actual typed permanent input rejection stops the whole ordered slice.
        // Reflection only constructs the package-private production exception; no fake reason strings.
        var reasonClass=Class.forName("com.socialhub.media.drive.CompanyThreadsLocalVideo$Reason");
        var reason=Arrays.stream(reasonClass.getEnumConstants()).filter(x->x.toString().equals("VIDEO_DURATION_EXCEEDED")).findFirst().orElseThrow();
        var constructor=DriveMediaCenterService.VideoRejected.class.getDeclaredConstructor(reasonClass);
        constructor.setAccessible(true);
        media.failures.put(VIDEO,(ApiException)constructor.newInstance(reason));
        media.restore.clear();media.convert.clear();
        batch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,rows,true,"THREADS");
        check(batch.readyRows().equals(Set.of(33)),"only earlier complete rows are ready");
        check(batch.durationBlockedRow()==34 && batch.resumeRow()==34 && !batch.uploadRetry(),"permanent row exact head");
        check(batch.invalidRows()==1 && batch.localVideoDeferredRows()==0,"permanent vs transient typed");
        check(media.convert.equals(List.of(VIDEO)),"only one rejected conversion");
        check(Collections.frequency(media.restore,IMAGE)==1,"later rows never restored");
        var cursor=CompanySheetDiscoveryRules.durationBlockedCursor(34);
        check(cursor.nextRow()==34 && !cursor.cycleComplete() && cursor.delaySeconds()==900,"bounded recheck, no cursor advance");
        check(CompanySheetDiscoveryRules.orderedHead(CompanySheetDiscoveryRules.ORDER_DURATION),"permanent state remains ordered");
        check(CompanySheetDiagnostics.dispatchWait(CompanySheetDiscoveryRules.ORDER_DURATION,0,false).equals(CompanySheetDiscoveryRules.ORDER_DURATION),"typed status shown");
        check(CompanySheetStateLabels.label(CompanySheetDiscoveryRules.ORDER_DURATION).contains("5 phút"),"specific status label");
        media.failures.clear();
        batch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(rows.get(1)),true,"THREADS");
        check(batch.readyRows().equals(Set.of(34)) && batch.durationBlockedRow()==null,"replacement can recover");
        // A generic provider error must not gain row-local deferral semantics.
        for(var status:List.of(HttpStatus.FORBIDDEN,HttpStatus.UNAUTHORIZED,HttpStatus.TOO_MANY_REQUESTS,HttpStatus.SERVICE_UNAVAILABLE,HttpStatus.CONFLICT)){
            var error=new ApiException(status,"provider");
            media.failures.put(VIDEO,error);media.restore.clear();
            try{drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video()),row(35,image(IMAGE))),true);
                throw new AssertionError("generic guard bypassed");}
            catch(ApiException ex){check(ex==error,"same error propagated");}
            check(!media.restore.contains(IMAGE),"later row not touched on global error");
        }
        media.failures.put(VIDEO,new ThreadsVideoNormalizer.Pending());
        batch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video()),row(35,image(IMAGE))),true);
        check(batch.resumeRow()==34 && batch.uploadRetry() && batch.readyRows().isEmpty(),"generic pending keeps same row");
        for(ApiException pending:List.of(new DriveMediaCenterService.MediaUploadPending(),
                new DriveMediaCenterService.MediaReadPending(DriveMediaRetryReason.READ_HTTP_429))){
            media.failures.put(VIDEO,pending);
            batch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video()),row(35,image(IMAGE))),true);
            check(batch.resumeRow()==34 && batch.uploadRetry() && batch.readyRows().isEmpty(),"typed provider retry keeps same row");
        }
        media.failures.put(VIDEO,new DriveMediaCenterService.LocalVideoDeferred(DriveMediaCenterService.LocalVideoDeferred.Reason.INPUT_PROBE));
        // Only the automatic incremental Threads path handles the new typed signal.
        for(String platform:List.of("FACEBOOK_PAGE","FACEBOOK_GROUP")){
            try{drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video())),true,platform);
                throw new AssertionError("other platform changed");}
            catch(DriveMediaCenterService.LocalVideoDeferred expected){checks++;}
        }
        try{drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video())),false,"THREADS");
            throw new AssertionError("nonincremental changed");}
        catch(DriveMediaCenterService.LocalVideoDeferred expected){checks++;}
        // Wrong media type still rejects the entire row before conversion.
        var wrongType=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,image(VIDEO))),true,"THREADS");
        check(wrongType.invalidRows()==1 && wrongType.localVideoDeferredRows()==0 && wrongType.readyRows().isEmpty(),"unexpected media type rejected");
        // Five attempted conversions, including failures, exhaust the same upload budget.
        media.convert.clear();
        var many=new ArrayList<CompanySheetRows.Row>();
        for(int n=40;n<=46;n++)many.add(row(n,video()));
        batch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,many,true);
        check(batch.localVideoDeferredRows()==5 && batch.resumeRow()==45 && media.convert.size()==5,"failed attempts count against slice budget");
        // An interrupt is not authorization to continue to another row.
        media.restore.clear();Thread.currentThread().interrupt();
        try {
            drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video()),row(35,image(IMAGE))),true);
            throw new AssertionError("interrupted deferral swallowed");
        } catch(ApiException expected){check(!media.restore.contains(IMAGE),"no later row after interrupt");}
        finally {Thread.interrupted();}
        // Revoked lease can't trigger any media access.
        db.allowed=false;media.restore.clear();
        try{drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video())),true);
            throw new AssertionError("revoked lease accepted");}
        catch(ApiException expected){check(media.restore.isEmpty(),"provider touched after revoked claim");}
        db.allowed=true;
        db.enoughLease=false;media.convert.clear();
        try{drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(34,video())),true);
            throw new AssertionError("late video conversion allowed");}
        catch(CompanySheetDraftService.MediaPreparationPending expected){
            check(media.convert.isEmpty(),"no conversion when lease too short");
        }
        db.enoughLease=true;

        // V114.18: use production prepareMediaBatch with typed image failures.
        media.failures.clear();media.needsUpload.add(EXTRA);
        for(var imageReason:DriveMediaCenterService.ImagePreparationDeferred.Reason.values()){
            var imageFailure=new DriveMediaCenterService.ImagePreparationDeferred(
                    DriveMediaCenterService.ImagePreparationDeferred.Stage.NORMALIZE,imageReason);
            media.failures.put(EXTRA,imageFailure);
            media.restore.clear();media.convert.clear();
            var imageBatch=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,
                    List.of(row(5,image(IMAGE)),row(6,image(IMAGE),image(EXTRA)),row(7,video())),true,"THREADS");
            check(imageBatch.readyRows().equals(Set.of(5)),"earlier row only; mixed failing row unbound");
            check(imageBatch.resumeRow()==6 && imageFailure.state().equals(imageBatch.imageWaitState()),"exact image hold");
            check(!media.restore.contains(VIDEO) && media.convert.equals(List.of(EXTRA)),"no later media processed");
        }
        media.failures.clear();
        var imageRecovery=drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(6,image(EXTRA))),true,"THREADS");
        check(imageRecovery.readyRows().equals(Set.of(6)) && imageRecovery.imageWaitState()==null,"typed image recovery");
        media.failures.put(EXTRA,new DriveMediaCenterService.ImagePreparationDeferred(
                DriveMediaCenterService.ImagePreparationDeferred.Stage.ORIGINAL_LOOKUP,
                DriveMediaCenterService.ImagePreparationDeferred.Reason.IO));
        for(String platform:List.of("FACEBOOK_PAGE","FACEBOOK_GROUP")){
            try{drafts.prepareMediaBatch(WORKSPACE,SOURCE,CLAIM,List.of(row(6,image(EXTRA))),true,platform);
                throw new AssertionError("image retry leaked into another platform");}
            catch(DriveMediaCenterService.ImagePreparationDeferred expected){checks++;}
        }
        media.failures.clear();
        var builder=new CompanySheetMediaBatch.Builder(List.of(34,35,36));
        builder.deferLocalVideo(34);builder.ready(35);
        var slice=builder.yieldBefore(36);
        check(slice.resumeRow()==36 && slice.localVideoDeferredRows()==1 && slice.readyRows().equals(Set.of(35)),"yield keeps precise resume");
        var end=new CompanySheetMediaBatch.Builder(List.of(36));
        end.deferLocalVideo(36);
        check(end.complete().resumeRow()==null && CompanySheetDiscoveryRules.afterPage(null).nextRow()==2,"tail returns next cycle");
        check(CompanySheetDiscoveryRules.localDeferralInSweep("WAIT_SCAN",34,1),"mark forward sweep");
        check(CompanySheetDiscoveryRules.localDeferralInSweep("WAIT_MEDIA_DEFERRED",36,0),"persist sweep marker on normal page");
        check(!CompanySheetDiscoveryRules.localDeferralInSweep("WAIT_MEDIA_DEFERRED",2,0),"new sweep can clear marker");

        // V114.9 prioritizes the exact earlier row but still preserves media backoff and active leases.
        var sourceService=new CompanySheetSourceService(null,null) {
            @Override Integer earlierUnboundApproval(UUID w,UUID id,int beforeRow,Set<Integer> bound){
                return CompanySheetOrderedRows.earlierUnboundApproval(
                    List.of(List.of("Duyệt Đăng"),List.of("Đăng"),List.of("Đăng")),beforeRow,bound);
            }
        };
        var discovery=new CompanySheetDiscoveryService(db,access,sourceService,drafts,null,new TransactionTemplate(tx),true,true,"api");
        try {
            check(discovery.waitForEarlierApproval(WORKSPACE,SOURCE,ACTOR,4,Set.of(3)),
                    "unbound earlier approved row still blocks later publication even when update affects zero rows");
            check(db.lastUpdate.contains("last_state='WAIT_ORDER_HEAD'") && db.lastUpdate.contains("'WAIT_MEDIA_DEFERRED'") && db.lastUpdate.contains("greatest(d.next_due_at,now())") && db.lastUpdate.contains("d.lease_until IS NULL"),"targeted rewind preserves backoff and lease");
            check(!discovery.waitForEarlierApproval(WORKSPACE,SOURCE,ACTOR,4,Set.of(2,3)),
                "all earlier approvals accounted for");
        } finally {discovery.destroy();}
        check(CompanySheetStateLabels.label("WAIT_MEDIA_DEFERRED").contains("giữ thứ tự đăng"),"safe state label");
        System.out.println("LOCAL VIDEO DEFERRAL: "+checks+" checks PASS");
    }
}
