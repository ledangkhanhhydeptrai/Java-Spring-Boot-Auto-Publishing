package com.socialhub.media.drive;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.media.service.implement.CloudinaryStorageService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;

/** Actual registry/Media Center code + disposable PostgreSQL; provider and auth identity fixtures only. */
public class DriveOAuthCheck {
    static final UUID A=UUID.fromString("00000000-0000-0000-0000-000000000001"),B=UUID.fromString("00000000-0000-0000-0000-000000000002"),C=UUID.fromString("00000000-0000-0000-0000-000000000009");
    static final UUID UA=UUID.fromString("00000000-0000-0000-0000-000000000003"),UB=UUID.fromString("00000000-0000-0000-0000-000000000010");
    static final String LEGACY="fixture_legacy_root",FOLDER="fixture_oauth_folder",FILE="fixture_oauth_child";
    static final String LEGACY_URL="https://drive.google.com/file/d/"+LEGACY+"/view",OAUTH_URL="https://drive.google.com/drive/folders/"+FOLDER;
    static int passed;
    static void ok(boolean x,String text){if(!x)throw new AssertionError(text);passed++;System.out.println("PASS: "+text);}
    static void reject(Runnable r,HttpStatus status,String text){try{r.run();}catch(ApiException e){ok(e.status==status,text+" ("+e.status+")");return;}throw new AssertionError(text);}
    static void set(Object o,Class<?> cls,String name,Object value)throws Exception{Field f=cls.getDeclaredField(name);f.setAccessible(true);f.set(o,value);}
    static String query(String url,String key){return Arrays.stream(URI.create(url).getRawQuery().split("&")).map(x->x.split("=",2)).filter(x->x[0].equals(key)).map(x->URLDecoder.decode(x[1],StandardCharsets.UTF_8)).findFirst().orElseThrow();}
    static class Actor extends AccessService {
        UUID user=UB;
        Actor(){super(null,null);}
        @Override public UUID userId(){return user;}
        @Override public void owner(UUID w){if(!Objects.equals(w.equals(A)?UA:(w.equals(B)||w.equals(C)?UB:null),user))throw new ApiException(HttpStatus.FORBIDDEN,"fixture owner only");}
        @Override public void admin(UUID w){owner(w);}
    }
    static class Provider extends DriveOAuthService {
        int codes,refreshes;String expectedChallenge;
        Provider(JdbcTemplate db,Actor a){super(db,a);}
        @Override Token exchange(Map<String,String> extra,boolean initial){
            if(initial){
                codes++;
                try{String got=Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(extra.get("code_verifier").getBytes(StandardCharsets.US_ASCII)));if(!got.equals(expectedChallenge))throw new AssertionError("PKCE mismatch");}catch(java.security.NoSuchAlgorithmException e){throw new AssertionError(e);}
                if(!"fixture-code".equals(extra.get("code")))throw new AssertionError("unexpected fake code");
                return new Token("fixture-initial-access","fixture-refresh",3600);
            }
            refreshes++;
            if(!Set.of("fixture-refresh","fixture-rotated").contains(extra.get("refresh_token")))throw new AssertionError("wrong token");
            return new Token("fixture-delegated-access","fixture-rotated",3600);
        }
    }
    static class FakeState {int legacy,delegated,downloads;boolean revokeChild;}
    static class FakeDrive extends GoogleDriveMediaClient {
        final FakeState s; final Supplier<String> token;
        FakeDrive(FakeState s,Supplier<String> t){this.s=s;this.token=t;}
        @Override public GoogleDriveMediaClient withToken(Supplier<String> t){return new FakeDrive(s,t);}
        void auth(String id){
            if(token==null){s.legacy++;if(!LEGACY.equals(id))throw new AssertionError("service account fallback");}
            else{s.delegated++;if(!"fixture-delegated-access".equals(token.get()))throw new AssertionError("wrong OAuth identity");if(LEGACY.equals(id))throw new AssertionError("OAuth used on legacy fixture");if(FILE.equals(id)&&s.revokeChild)throw new IllegalStateException("fixture child no longer accessible");}
        }
        DriveMediaPlan.FileInfo file(String id){return new DriveMediaPlan.FileInfo(id,null,"fixture.jpg","image/jpeg",3,"1","00000000000000000000000000000000",true,false,null);}
        @Override public DriveMediaPlan.FileInfo get(String id,String key){auth(id);return FOLDER.equals(id)?new DriveMediaPlan.FileInfo(id,null,"folder",DriveMediaPlan.FOLDER,-1,null,null,false,false,null):file(id);}
        @Override public List<DriveMediaPlan.FileInfo> children(DriveMediaPlan.FileInfo folder){auth(folder.id());return List.of(file(FILE));}
        @Override public byte[] download(DriveMediaPlan.Asset a){auth(a.driveId());s.downloads++;return new byte[]{(byte)255,(byte)216,(byte)255};}
    }
    static class FakeCloud extends CloudinaryStorageService {
        int uploads;FakeCloud(){super(null);}
        @Override public String uploadImage(byte[] bytes,String id){uploads++;return "https://res.cloudinary.com/fixture/image/upload/"+id+".jpg";}
    }
    static DriveMediaCenterService.Request source(String url){return new DriveMediaCenterService.Request(url,"",null,false);}
    public static void main(String[] args)throws Exception{
        if(!"true".equals(System.getenv("GITHUB_ACTIONS"))||!"github-hosted".equals(System.getenv("RUNNER_ENVIRONMENT")))throw new IllegalStateException("CI fixture only");
        var ds=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:55461/socialhub_oauth_test","fixture","fixture-only");
        JdbcTemplate db=new JdbcTemplate(ds);Actor actor=new Actor();Provider oauth=new Provider(db,actor);
        for(var entry:Map.<String,Object>of("enabled",true,"mediaEnabled",true,"legacyWorkspace",A.toString(),"clientId","fixture-client","clientSecret","fixture-secret","redirectUri","https://fixture.invalid/excel-imports","tokenKey",Base64.getEncoder().encodeToString(new byte[32])).entrySet())set(oauth,DriveOAuthService.class,entry.getKey(),entry.getValue());
        FakeState fs=new FakeState();FakeCloud cloud=new FakeCloud();var registry=new DriveRootRegistry(db,actor,new DataSourceTransactionManager(ds));
        var media=new DriveMediaCenterService(new FakeDrive(fs,null),cloud,actor,db,registry,oauth);
        Map<String,Object> config=new HashMap<>();config.put("enabled",true);config.put("allowedWorkspace",A.toString());config.put("allowedRoots",LEGACY);config.put("additionalWorkspaceRoots","");config.put("maxFiles",100);config.put("maxEntries",1000);config.put("maxDepth",10);config.put("maxImage",10);config.put("maxVideo",50);config.put("maxTotal",250);
        for(var entry:config.entrySet())set(media,DriveMediaCenterService.class,entry.getKey(),entry.getValue());
        actor.user=UA;
        ok(oauth.status(A).mode().equals("LEGACY_FIXED"),"legacy workspace remains fixed");
        ok(media.direct(A,source(LEGACY_URL),false).items().size()==1,"existing Service Account preview still works");
        int legacyBefore=fs.legacy;
        actor.user=UB;
        reject(()->media.direct(B,source(OAUTH_URL),false),HttpStatus.FORBIDDEN,"unconnected new workspace blocked");
        String url=oauth.start(B).authorizationUrl();String state=query(url,"state");oauth.expectedChallenge=query(url,"code_challenge");
        ok(state.matches("[A-Za-z0-9_-]{43}")&&query(url,"scope").equals(DriveOAuthService.SCOPE)&&query(url,"code_challenge_method").equals("S256"),"OAuth state, readonly scope, PKCE");
        ok(!state.equals(db.queryForObject("SELECT state_hash FROM drive_workspace_oauth WHERE workspace_id=?",String.class,B)),"state hashed at rest");
        reject(()->oauth.finish(B,new DriveOAuthService.Finish("A".repeat(43),"fixture-code")),HttpStatus.CONFLICT,"wrong state rejected");
        reject(()->oauth.finish(C,new DriveOAuthService.Finish(state,"fixture-code")),HttpStatus.CONFLICT,"state cannot cross workspaces");
        actor.user=UA;
        reject(()->oauth.finish(B,new DriveOAuthService.Finish(state,"fixture-code")),HttpStatus.FORBIDDEN,"other owner cannot complete");
        actor.user=UB;
        ok(oauth.finish(B,new DriveOAuthService.Finish(state,"fixture-code")).mode().equals("CONNECTED"),"owner can complete connection");
        ok(oauth.codes==1,"only matching callback exchanges code");
        reject(()->oauth.finish(B,new DriveOAuthService.Finish(state,"fixture-code")),HttpStatus.CONFLICT,"callback replay rejected");
        ok(!db.queryForObject("SELECT refresh_cipher FROM drive_workspace_oauth WHERE workspace_id=?",String.class,B).contains("fixture-refresh"),"encrypted refresh token persisted");
        var p=media.direct(B,source(OAUTH_URL),false);
        ok(p.items().size()==1&&fs.delegated>0&&fs.legacy==legacyBefore,"OAuth preview without approved roots; no shared Service Account");
        var batch=new DriveMediaCenterService.BatchRequest(p.fingerprint(),0,true);
        var b=media.convertBatch(B,batch);
        ok(b.done()&&b.items().get(0).status().equals("READY")&&cloud.uploads==1,"OAuth batch converts media");
        var reused=media.convertBatch(B,batch);
        ok(reused.items().get(0).status().equals("REUSED_CACHE")&&cloud.uploads==1,"same asset reuses cache after authorization");
        fs.revokeChild=true;
        reject(()->media.convertBatch(B,batch),HttpStatus.SERVICE_UNAVAILABLE,"revoked child cannot return cached URL");
        fs.revokeChild=false;
        ok(oauth.refreshes>0,"refresh flow exercised with simulated Google response");
        oauth.disconnect(B);
        ok(oauth.binding(B).status().equals("DISCONNECTED")&&db.queryForObject("SELECT refresh_cipher IS NULL FROM drive_workspace_oauth WHERE workspace_id=?",Boolean.class,B),"disconnect deletes local refresh token");
        reject(()->media.convertBatch(B,batch),HttpStatus.FORBIDDEN,"disconnected workspace cannot continue batch");
        String url2=oauth.start(B).authorizationUrl();oauth.expectedChallenge=query(url2,"code_challenge");
        oauth.finish(B,new DriveOAuthService.Finish(query(url2,"state"),"fixture-code"));
        reject(()->media.convertBatch(B,batch),HttpStatus.CONFLICT,"old plan cannot use new OAuth generation");
        ok(fs.legacy==legacyBefore&&cloud.uploads==1,"no fallback or duplicate upload in failure paths");
        reject(()->oauth.start(A),HttpStatus.FORBIDDEN,"non-owner cannot switch fixed workspace");
        actor.user=UA;
        String fixedUrl=oauth.start(A).authorizationUrl();oauth.expectedChallenge=query(fixedUrl,"code_challenge");
        ok(oauth.status(A).mode().equals("PENDING"),"fixed workspace owner can start OAuth");
        reject(()->media.direct(A,source(LEGACY_URL),false),HttpStatus.FORBIDDEN,"pending fixed workspace interactive access does not fall back");
        ok(oauth.finish(A,new DriveOAuthService.Finish(query(fixedUrl,"state"),"fixture-code")).mode().equals("CONNECTED"),"fixed workspace callback succeeds");
        int beforeFixed=fs.legacy;
        ok(media.direct(A,source(OAUTH_URL),false).items().size()==1&&fs.legacy==beforeFixed,"fixed workspace interactive preview uses delegated identity");
        // Fanpage preparation retains the explicitly configured legacy roots and identity.
        var legacyAsset=DriveMediaPlan.plan(LEGACY_URL,"",Set.of(LEGACY),new FakeDrive(fs,null),new DriveMediaPlan.Limits(100,1000,10,10485760,52428800,262144000)).assets().get(0);
        int beforeFanpage=fs.legacy;
        ok(media.convertPreparedAsset(A,legacyAsset,Set.of(LEGACY))!=null&&fs.legacy>beforeFanpage,"fixed Fanpage preparation still uses Service Account");
        oauth.disconnect(A);
        reject(()->media.direct(A,source(LEGACY_URL),false),HttpStatus.FORBIDDEN,"disconnected fixed workspace interactive access does not fall back");
        ok(media.convertPreparedAsset(A,legacyAsset,Set.of(LEGACY))!=null,"Fanpage preparation remains available after OAuth disconnect");
        System.out.println("OAUTH DB AND SCOPED MEDIA FIXTURE PASS: "+passed+" checks (provider simulated)");
    }
}
