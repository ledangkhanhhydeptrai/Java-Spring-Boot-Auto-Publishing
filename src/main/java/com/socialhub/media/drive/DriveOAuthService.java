package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Service
public class DriveOAuthService {
    public static final String SCOPE="https://www.googleapis.com/auth/drive.readonly";
    private static final SecureRandom RANDOM=new SecureRandom();
    private final JdbcTemplate db; private final AccessService access;
    private final ObjectMapper mapper=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();
    @Value("${app.media.drive-oauth.enabled:false}") private boolean enabled;
    @Value("${app.media.drive-center.enabled:false}") private boolean mediaEnabled;
    @Value("${app.media.drive-center.workspace-id:}") private String legacyWorkspace;
    @Value("${app.media.drive-oauth.client-id:}") private String clientId;
    @Value("${app.media.drive-oauth.client-secret:}") private String clientSecret;
    @Value("${app.media.drive-oauth.redirect-uri:}") private String redirectUri;
    @Value("${app.media.drive-oauth.token-key:}") private String tokenKey;
    public DriveOAuthService(JdbcTemplate db,AccessService access){this.db=db;this.access=access;}
    public record Status(boolean enabled,String mode) {}
    public record Start(String authorizationUrl) {}
    public record Finish(String state,String code) {}
    public record Binding(UUID generation,String status) {}
    private record Pending(UUID generation,String verifier) {}
    record Token(String access,String refresh,long expires) {}
    private record Refresh(String cipher,UUID owner) {}
    private static ApiException error(HttpStatus status,String message){return new ApiException(status,message);}
    private static String enc(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    private static String form(Map<String,String> fields){
        var result=new StringJoiner("&");fields.forEach((k,v)->result.add(enc(k)+"="+enc(v)));return result.toString();
    }
    private static String random(){byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private static String challenge(String verifier){try{return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));}catch(Exception e){throw new IllegalStateException("PKCE unavailable");}}
    private DriveTokenCipher cipher(){return new DriveTokenCipher(tokenKey);}
    private void configured(){
        if(!enabled||!mediaEnabled) throw error(HttpStatus.FORBIDDEN,"Google Drive OAuth is disabled");
        try {
            URI uri=URI.create(redirectUri);
            if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||!"/excel-imports".equals(uri.getPath())||clientId.isBlank()||clientSecret.isBlank()) throw new IllegalArgumentException();
            cipher();
        }catch(RuntimeException e){throw error(HttpStatus.SERVICE_UNAVAILABLE,"Google Drive OAuth configuration incomplete");}
    }
    private MaintenanceGate.Lease lease(){var l=MaintenanceGate.tryEnter();if(l==null)throw error(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");return l;}
    /** A tombstone is retained: disconnected OAuth workspaces never silently fall back to ADC. */
    public Binding binding(UUID workspace){
        var rows=db.query("SELECT generation,status FROM drive_workspace_oauth WHERE workspace_id=?",(r,n)->new Binding(r.getObject(1,UUID.class),r.getString(2)),workspace);
        return rows.isEmpty()?null:rows.get(0);
    }
    private boolean fixed(UUID workspace){return workspace.toString().equals(legacyWorkspace.strip());}
    public Status status(UUID workspace){access.owner(workspace);var b=binding(workspace);return new Status(enabled&&mediaEnabled,b==null?(fixed(workspace)?"LEGACY_FIXED":"LEGACY"):b.status());}
    public Start start(UUID workspace){
        access.owner(workspace); configured();
        if(fixed(workspace))throw error(HttpStatus.CONFLICT,"The original Fanpage workspace retains its legacy Drive configuration");
        UUID owner=access.userId();
        try(var l=lease()){
            UUID generation=UUID.randomUUID();String state=random(), verifier=random();
            int changed=db.update("""
                INSERT INTO drive_workspace_oauth(workspace_id,generation,connected_by,status,state_hash,verifier_cipher,state_expires_at)
                VALUES (?,?,?,'PENDING',?,?,now()+interval '10 minutes')
                ON CONFLICT(workspace_id) DO UPDATE SET generation=excluded.generation,connected_by=excluded.connected_by,
                status='PENDING',state_hash=excluded.state_hash,verifier_cipher=excluded.verifier_cipher,state_expires_at=excluded.state_expires_at,
                refresh_cipher=NULL,updated_at=now() WHERE drive_workspace_oauth.status<>'CONNECTED'
                """,workspace,generation,owner,DriveMediaPlan.sha256(state),cipher().seal(verifier,workspace,generation,"pkce"));
            if(changed!=1)throw error(HttpStatus.CONFLICT,"Disconnect current Drive connection before reconnecting");
            return new Start("https://accounts.google.com/o/oauth2/v2/auth?"+form(Map.of(
                "client_id",clientId,"redirect_uri",redirectUri,"response_type","code","scope",SCOPE,"access_type","offline",
                "prompt","consent","state",state,"code_challenge",challenge(verifier),"code_challenge_method","S256")));
        }
    }
    public Status finish(UUID workspace,Finish req){
        access.owner(workspace);configured();
        if(fixed(workspace))throw error(HttpStatus.CONFLICT,"The original Fanpage workspace retains its legacy Drive configuration");
        UUID owner=access.userId();
        if(req==null||req.state()==null||!req.state().matches("[A-Za-z0-9_-]{43}")||req.code()==null||req.code().isBlank()||req.code().length()>4096)throw error(HttpStatus.BAD_REQUEST,"Invalid Google OAuth callback");
        try(var l=lease()){
            // Atomically consume the state. Claiming moves it to a tombstone even if exchange fails.
            var rows=db.query("""
                WITH pending AS (SELECT generation,verifier_cipher FROM drive_workspace_oauth
                  WHERE workspace_id=? AND connected_by=? AND status='PENDING' AND state_hash=? AND state_expires_at>now() FOR UPDATE)
                UPDATE drive_workspace_oauth d SET status='DISCONNECTED',state_hash=NULL,verifier_cipher=NULL,state_expires_at=NULL,updated_at=now()
                FROM pending p WHERE d.workspace_id=? AND d.generation=p.generation AND d.status='PENDING'
                RETURNING p.generation,p.verifier_cipher
                """,(r,n)->new Pending(r.getObject(1,UUID.class),r.getString(2)),workspace,owner,DriveMediaPlan.sha256(req.state()),workspace);
            if(rows.size()!=1)throw error(HttpStatus.CONFLICT,"Drive OAuth state expired or already used; connect again");
            Pending p=rows.get(0);
            String verifier=cipher().open(p.verifier(),workspace,p.generation(),"pkce");
            Token t=exchange(Map.of("grant_type","authorization_code","code",req.code(),"redirect_uri",redirectUri,"code_verifier",verifier),true);
            access.owner(workspace);
            int changed=db.update("UPDATE drive_workspace_oauth SET status='CONNECTED',refresh_cipher=?,updated_at=now() WHERE workspace_id=? AND generation=? AND connected_by=? AND status='DISCONNECTED'",cipher().seal(t.refresh(),workspace,p.generation(),"refresh"),workspace,p.generation(),owner);
            if(changed!=1)throw error(HttpStatus.CONFLICT,"Drive connection changed; connect again");
            return new Status(true,"CONNECTED");
        }
    }
    public Status disconnect(UUID workspace){
        access.owner(workspace);try(var l=lease()){
            // Never create a tombstone for an untouched legacy workspace.
            db.update("UPDATE drive_workspace_oauth SET generation=?,status='DISCONNECTED',state_hash=NULL,verifier_cipher=NULL,state_expires_at=NULL,refresh_cipher=NULL,updated_at=now() WHERE workspace_id=?",UUID.randomUUID(),workspace);
            return status(workspace);
        }
    }
    Token exchange(Map<String,String> extra,boolean initial){
        var params=new HashMap<>(extra);params.put("client_id",clientId);params.put("client_secret",clientSecret);
        HttpRequest req=HttpRequest.newBuilder(URI.create("https://oauth2.googleapis.com/token")).timeout(Duration.ofSeconds(20))
                .header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form(params))).build();
        var future=http.sendAsync(req,info->new GoogleDriveMediaClient.BoundedSubscriber(128*1024));
        try {
            var res=future.get(20,TimeUnit.SECONDS);
            if(res.statusCode()==429||res.statusCode()>=500)throw error(HttpStatus.SERVICE_UNAVAILABLE,"Google OAuth temporarily unavailable; retry later");
            if(res.statusCode()!=200)throw error(HttpStatus.FORBIDDEN,"Google Drive authorization rejected; reconnect Drive");
            JsonNode json=mapper.readTree(res.body());String token=json.path("access_token").asText("");String refresh=json.path("refresh_token").asText("");
            String scope=json.path("scope").asText("");long expires=json.path("expires_in").asLong(0);
            if(token.isBlank()||token.length()>16384||expires<1||!"Bearer".equalsIgnoreCase(json.path("token_type").asText(""))||refresh.length()>16384||((initial||!scope.isBlank())&&!Arrays.asList(scope.split("\\s+")).contains(SCOPE))||(initial&&refresh.isBlank()))
                throw error(HttpStatus.FORBIDDEN,"Google did not grant offline Drive read access; reconnect Drive");
            return new Token(token,refresh,expires);
        }catch(ApiException e){throw e;}catch(InterruptedException e){future.cancel(true);Thread.currentThread().interrupt();throw error(HttpStatus.SERVICE_UNAVAILABLE,"Google OAuth interrupted");}
        catch(Exception e){future.cancel(true);throw error(HttpStatus.SERVICE_UNAVAILABLE,"Google OAuth unavailable; retry later");}
    }
    /** Per-operation supplier. Validate the exact binding and owner before each request, including cached tokens. */
    public Supplier<String> tokens(UUID workspace,UUID generation){
        configured();access.owner(workspace); UUID owner=access.userId();
        return new Supplier<>() {
            private String token; private long validUntil;
            @Override public synchronized String get(){
                access.owner(workspace);
                var rows=db.query("SELECT refresh_cipher,connected_by FROM drive_workspace_oauth WHERE workspace_id=? AND generation=? AND status='CONNECTED'",(r,n)->new Refresh(r.getString(1),r.getObject(2,UUID.class)),workspace,generation);
                if(rows.size()!=1||!owner.equals(access.userId())||!owner.equals(rows.get(0).owner()))throw error(HttpStatus.FORBIDDEN,"Drive connection changed or owner changed; reconnect Drive");
                if(token!=null&&System.currentTimeMillis()<validUntil)return token;
                String previous=rows.get(0).cipher();String refresh=cipher().open(previous,workspace,generation,"refresh");
                Token t=exchange(Map.of("grant_type","refresh_token","refresh_token",refresh),false);
                // Google normally retains the refresh token; if rotated, persist only against this exact binding.
                String next=t.refresh().isBlank()?previous:cipher().seal(t.refresh(),workspace,generation,"refresh");
                int changed=db.update("UPDATE drive_workspace_oauth SET refresh_cipher=?,updated_at=now() WHERE workspace_id=? AND generation=? AND status='CONNECTED' AND connected_by=? AND refresh_cipher=?",next,workspace,generation,owner,previous);
                if(changed!=1)throw error(HttpStatus.CONFLICT,"Drive connection changed; retry with fresh preview");
                token=t.access();validUntil=System.currentTimeMillis()+Math.max(0,Math.min(3600,t.expires())-60)*1000;
                return token;
            }
        };
    }
}
