package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.media.drive.DriveMediaCenterService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import java.util.*;

public final class CompanySheetSelfHostedMigrationSmoke {
    private static final UUID W=UUID.randomUUID(), P=UUID.randomUUID();
    private static final CompanySheetDispatchGuard.Row D=new CompanySheetDispatchGuard.Row(W,UUID.randomUUID(),2,P,"sheet",1,"fp",UUID.randomUUID(),"caption","THREADS","","");
    private static int checks;
    private static void check(boolean b,String msg){if(!b)throw new AssertionError(msg);checks++;}
    private static void rejects(Runnable r){try{r.run();throw new AssertionError("expected rejection");}catch(ApiException expected){checks++;}}
    private static String key(char c){return "drive_v2_"+String.valueOf(c).repeat(64);}
    private static CompanySheetThreadsVideoDrafts.Media old(String type,char k){
        String source="https://drive.google.com/file/d/testFile"+k+"123/view";
        String url="https://res.cloudinary.com/test/"+type.toLowerCase(Locale.ROOT)+"/upload/v123/test";
        return new CompanySheetThreadsVideoDrafts.Media(UUID.randomUUID(),type,url,source,W,source,type,key(k),url);
    }
    private static String next(String old){return old.substring(0,9)+"f"+old.substring(10);}
    private static String ref(String key){return "https://example.invalid/socialhub-media-v1/ref/"+W+"/"+key+"/fixture";}
    private static String snapshot(List<CompanySheetThreadsVideoDrafts.Media> rows){
        return String.join("\n",rows.stream().map(m->m.id()+":"+m.type()+":"+m.url()).toList());
    }
    private static final class Drive extends DriveMediaCenterService {
        boolean enabled=true,valid=true,fail=false,stale=false,recheckFails=false;
        int prepared,localChecks,recovered,rechecked;
        Drive(){super(null,null,null,null,null,null,null);}
        @Override public boolean selfHostedThreadsWritesEnabled(){return enabled;}
        @Override public boolean localThreadsVideoEnabled(){return true;}
        @Override public boolean validLocalVideoReceipt(UUID w,String k,String u){localChecks++;return true;}
        @Override public boolean validSelfHostedReceipt(UUID w,String k,String type,String u){return valid && W.equals(w) && ref(k).equals(u);}
        @Override public ManagedMediaReceipt prepareExistingSelfHostedMedia(UUID w,String src,String k,String type){
            check(W.equals(w),"tenant");check(src.startsWith("https://drive.google.com/"),"no CDN fetch");
            if(fail)throw new MediaUploadPending();
            if(stale)throw new LegacyVideoRevisionMismatch();
            prepared++;return new ManagedMediaReceipt(next(k),ref(next(k)));
        }
        @Override public ManagedMediaReceipt prepareApprovedCurrentSelfHostedVideo(UUID w,String src,String k,String oldUrl){
            check(W.equals(w) && src.startsWith("https://drive.google.com/"),"recovery scope");
            check(oldUrl.startsWith("https://res.cloudinary.com/"),"old receipt only");
            recovered++;return new ManagedMediaReceipt(next(k),ref(next(k)));
        }
        @Override public void verifyApprovedCurrentSelfHostedVideo(UUID w,String src,String oldKey,String newKey,String url){
            check(W.equals(w) && next(oldKey).equals(newKey) && ref(newKey).equals(url),"exact recovered receipt");
            if(recheckFails)throw new LegacyVideoRevisionMismatch();
            rechecked++;
        }
    }
    /** Fake DB boundary; mutation simulation only. Production transaction/lock is existing dispatcher. */
    private static final class Db extends JdbcTemplate {
        List<CompanySheetThreadsVideoDrafts.Media> rows=new ArrayList<>();
        final Map<String,String> mappings=new HashMap<>();
        int writes;
        @Override @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args){
            check(Arrays.equals(args,new Object[]{P}),"post scope");
            check(sql.contains("ORDER BY pm.display_order,pm.id"),"stable order");
            return (List<T>)List.copyOf(rows);
        }
        @Override public <T> T queryForObject(String sql,Class<T> type,Object... args){
            check(W.equals(args[0]),"mapping query tenant");
            return type.cast(mappings.get(args[1]));
        }
        @Override public int update(String sql,Object... args){
            writes++;
            if(sql.contains("INSERT INTO drive_persistent_media_mapping")){
                check(W.equals(args[0]),"mapping tenant");mappings.putIfAbsent((String)args[1],(String)args[2]);return 1;
            }
            if(sql.contains("UPDATE drive_import_media_bindings")){
                check(W.equals(args[2]),"binding tenant");return 1;
            }
            check(sql.contains("UPDATE post_media") && P.equals(args[2]),"only exact post media");
            for(int i=0;i<rows.size();i++){
                var m=rows.get(i);
                if(m.id().equals(args[1])){
                    String k=next(m.key()),u=(String)args[0];
                    rows.set(i,new CompanySheetThreadsVideoDrafts.Media(m.id(),m.type(),u,m.source(),W,m.bindingSource(),m.type(),k,u));return 1;
                }
            }
            return 0;
        }
    }
    public static void main(String[] args){
        var db=new Db();var drive=new Drive();var svc=new CompanySheetThreadsVideoDrafts(db,null,drive);
        var image=old("IMAGE",'a');var video=old("VIDEO",'b');
        var direct=new CompanySheetThreadsVideoDrafts.Media(UUID.randomUUID(),"IMAGE","https://res.cloudinary.com/test/direct.jpg","https://res.cloudinary.com/test/direct.jpg",null,null,null,null,null);
        db.rows=new ArrayList<>(List.of(image,video,direct));
        var before=snapshot(db.rows);var plan=svc.prepare(D,before);
        check(plan.changes().size()==2 && drive.prepared==2,"image and old local video migrated");
        check(drive.localChecks==0 && db.writes==0,"no capacity for legacy bypass or premature DB mutation");
        drive.valid=false;rejects(()->svc.apply(D,plan));check(db.writes==0,"validate before any mutation");
        drive.valid=true;
        db.rows=new ArrayList<>(List.of(video,image,direct));rejects(()->svc.apply(D,plan));check(db.writes==0,"order race");
        db.rows=new ArrayList<>(List.of(image,video,direct));
        String after=svc.apply(D,plan);
        check(after.equals(snapshot(db.rows)) && db.writes==6,"exact final snapshot");
        check(db.rows.get(0).id().equals(image.id()) && db.rows.get(1).id().equals(video.id()) && db.rows.get(2).equals(direct),"IDs/order/direct compatibility");
        check(svc.prepare(D,after).changes().isEmpty() && drive.prepared==2,"already managed unchanged");
        db.rows=new ArrayList<>(List.of(image,video));
        drive.fail=true;rejects(()->svc.prepare(D,snapshot(db.rows)));check(db.writes==6,"failure no post changes");
        drive.fail=false;
        var foreign=new CompanySheetThreadsVideoDrafts.Media(image.id(),image.type(),image.url(),image.source(),UUID.randomUUID(),image.source(),image.type(),image.key(),image.url());
        db.rows=new ArrayList<>(List.of(foreign));rejects(()->svc.prepare(D,snapshot(db.rows)));check(drive.prepared==2,"foreign binding rejected");
        db.rows=new ArrayList<>(List.of(image,video));drive.enabled=false;
        check(svc.prepare(D,snapshot(db.rows)).changes().isEmpty() && drive.localChecks==1,"disabled legacy behavior");
        drive.enabled=true;drive.stale=true;db.rows=new ArrayList<>(List.of(video));
        int beforeWrites=db.writes;
        var recovered=svc.prepare(D,snapshot(db.rows));
        check(recovered.revisionRecovery() && drive.recovered==1 && db.writes==beforeWrites,"recover only exact unclaimed video");
        rejects(()->svc.apply(D,recovered));check(db.writes==beforeWrites,"no unverified recovery");
        drive.recheckFails=true;rejects(()->svc.verifyRecoveredRevisions(D,recovered));
        check(db.writes==beforeWrites,"revision changed again no writes");
        drive.recheckFails=false;
        var confirmed=svc.verifyRecoveredRevisions(D,recovered);
        check(confirmed.recoveryVerified() && drive.rechecked==1,"revision revalidated");
        svc.apply(D,confirmed);
        check(db.rows.getFirst().id().equals(video.id()) && db.rows.getFirst().source().equals(video.source())
                && db.writes==beforeWrites+3,"same media ID/link; exactly one receipt swap");
        db.rows=new ArrayList<>(List.of(image));
        rejects(()->svc.prepare(D,snapshot(db.rows)));
        check(drive.recovered==1,"no image recovery");
        drive.stale=false;drive.fail=true;db.rows=new ArrayList<>(List.of(video));
        rejects(()->svc.prepare(D,snapshot(db.rows)));
        check(drive.recovered==1,"no generic failure recovery");
        check(CompanySheetStateLabels.label("VIDEO_DURATION_EXCEEDED").contains("không tự cắt"),"explicit hold label");
        System.out.println("SELF-HOSTED DRAFT MIGRATION: "+checks+" checks PASS");
    }
}
