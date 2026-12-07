package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.net.URI;
import java.net.http.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Owner provisioning and explicit Workspace-scoped credentials for an isolated media test. */
@Service
public class WorkspaceGoogleIdentityService {
    private static final String IAM="https://iam.googleapis.com/v1/projects/";
    private static final String TOKEN="https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/";
    private static final String CLOUD="https://www.googleapis.com/auth/cloud-platform";
    private static final String DRIVE="https://www.googleapis.com/auth/drive.readonly";
    private static final String SHEET="https://www.googleapis.com/auth/spreadsheets.readonly";
    private static final Pattern SHEET_URL=Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,128})(?:[/\\?#].*)?$");
    private final AccessService access;
    private final ObjectMapper mapper;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Semaphore slots=new Semaphore(2);
    private final Semaphore creation=new Semaphore(1);
    private long lastCreate;
    private GoogleCredentials bootstrap;
    @Value("${app.google.workspace-identity.media-test-enabled:false}") private boolean mediaTest;
    @Value("${app.publisher-enabled:false}") private boolean publisherEnabled;
    @Value("${app.threads.publisher-enabled:false}") private boolean threadsPublisherEnabled;
    @Value("${app.facebook.bulk-enabled:false}") private boolean facebookBulkEnabled;
    @Value("${app.automation.live.enabled:false}") private boolean automationLiveEnabled;
    @Value("${app.group.sheet-auto.enabled:false}") private boolean groupAutoEnabled;
    @Value("${app.google-sheets.private-results.enabled:false}") private boolean privateResultsEnabled;
    @Value("${app.google-sheets.private-results.worker-enabled:false}") private boolean privateResultsWorkerEnabled;
    @Value("${app.google.workspace-identity.live-workspaces:}") private String liveWorkspaceConfig;
    private Set<UUID> liveWorkspaces=Set.of();
    @Value("${app.google.workspace-identity.automatic-enabled:false}") private boolean automaticEnabled;
    @jakarta.annotation.PostConstruct
    void validateTestMode(){
        if(liveWorkspaceConfig!=null&&!liveWorkspaceConfig.isBlank()){
            Set<UUID> parsed=new HashSet<>();
            for(String value:liveWorkspaceConfig.split(",",-1)){
                String id=value.strip();
                UUID uuid=UUID.fromString(id);
                if(!uuid.toString().equalsIgnoreCase(id))throw new IllegalArgumentException("Invalid Workspace identity allowlist");
                parsed.add(uuid);
            }
            liveWorkspaces=Set.copyOf(parsed);
            if(mediaTest||!enabled||bootstrapFile.isBlank()||project.isBlank())
                throw new IllegalStateException("Workspace identity live allowlist requires a configured pilot and disabled isolated test mode");
        }
        if(automaticEnabled&&(mediaTest||!enabled||bootstrapFile.isBlank()||project.isBlank()))
            throw new IllegalStateException("Automatic Workspace identities require configured pilot credentials and disabled isolated mode");
        if(mediaTest) requireMediaTest();
    }
    public boolean workspaceIdentityEnabled(UUID workspace){
        Objects.requireNonNull(workspace,"Workspace required");
        return mediaTest||automaticEnabled||liveWorkspaces.contains(workspace);
    }
    public boolean workspaceRoutingActive(){return mediaTest||automaticEnabled||!liveWorkspaces.isEmpty();}
    private boolean pilotAvailable(UUID workspace){
        return enabled&&(automaticEnabled||liveWorkspaces.isEmpty()||liveWorkspaces.contains(workspace));
    }
    private void requireWorkspaceMode(UUID workspace){
        if(mediaTest){requireMediaTest();return;}
        if(!enabled||!workspaceIdentityEnabled(workspace))
            throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Workspace identity is not enabled for this Workspace");
    }
    private record CachedToken(String value,java.time.Instant expires) {}
    private record SheetTokenKey(UUID workspace, boolean write) {}
    private final Map<SheetTokenKey,CachedToken> sheetTokens=new LinkedHashMap<>(16,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<SheetTokenKey,CachedToken> e){return size()>128;}
    };
    private final Map<UUID,CachedToken> driveTokens=new LinkedHashMap<>(16,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<UUID,CachedToken> e){return size()>128;}
    };
    public boolean mediaTestEnabled(){return mediaTest;}
    /** No fallback to ADC. This flag is for a disposable, non-publishing environment only. */
    private void requireMediaTest(){
        if(!mediaTest||!enabled||publisherEnabled||threadsPublisherEnabled||facebookBulkEnabled||automationLiveEnabled||groupAutoEnabled||privateResultsEnabled||privateResultsWorkerEnabled)
            throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Workspace identity media test requires the pilot and disabled publishers");
    }
    /** Server-internal only. The media service and its persisted worker check the Workspace role. */
    String workspaceDriveToken(UUID workspace){
        requireWorkspaceMode(workspace); access.admin(workspace);
        synchronized(driveTokens){
            var existing=driveTokens.get(workspace);
            if(existing!=null&&existing.expires().isAfter(java.time.Instant.now().plusSeconds(120)))return existing.value();
            if(!slots.tryAcquire())throw fail(HttpStatus.TOO_MANY_REQUESTS,"Identity service busy; retry later");
            try{
                String email=email(workspace),boot=bootstrapToken();
                String unique=resolveUniqueId(workspace,email,boot,automaticEnabled);
                if(unique==null)throw fail(HttpStatus.CONFLICT,"Workspace Google identity not ready; check identity and retry");
                Reply r=call(TOKEN+enc(unique)+":generateAccessToken","POST",boot,Map.of("scope",List.of(DRIVE),"lifetime","600s"),null);
                upstream(r);JsonNode n=json(r);String value=n.path("accessToken").asText();
                java.time.Instant expires;
                try{expires=java.time.Instant.parse(n.path("expireTime").asText());}catch(RuntimeException e){throw fail(HttpStatus.BAD_GATEWAY,"Invalid Google token expiration");}
                if(value.isBlank()||!expires.isAfter(java.time.Instant.now().plusSeconds(120))||expires.isAfter(java.time.Instant.now().plusSeconds(660)))
                    throw fail(HttpStatus.BAD_GATEWAY,"Invalid scoped Google credentials");
                driveTokens.put(workspace,new CachedToken(value,expires));return value;
            }finally{slots.release();}
        }
    }

    /**
     * Internal server API only. Callers must have verified Workspace membership or
     * resolved a persisted Workspace-bound connection/job. Scheduled writers have
     * no HTTP security context; do not infer Workspace from a thread-local.
     * The mode remains restricted to an isolated non-publishing test instance.
     */
    public String workspaceSheetToken(UUID workspace, boolean write){
        requireWorkspaceMode(workspace);
        Objects.requireNonNull(workspace,"Workspace required");
        var key=new SheetTokenKey(workspace,write);
        synchronized(sheetTokens){
            var existing=sheetTokens.get(key);
            if(existing!=null&&existing.expires().isAfter(java.time.Instant.now().plusSeconds(120)))return existing.value();
        }
        if(!slots.tryAcquire())throw fail(HttpStatus.TOO_MANY_REQUESTS,"Identity service busy; retry later");
        try{
            String account=email(workspace),boot=bootstrapToken();
            String unique=resolveUniqueId(workspace,account,boot,automaticEnabled&&!write);
            if(unique==null)throw fail(HttpStatus.CONFLICT,"Workspace Google identity not ready; check identity and share the Sheet first");
            String scope=write?"https://www.googleapis.com/auth/spreadsheets":SHEET;
            Reply r=call(TOKEN+enc(unique)+":generateAccessToken","POST",boot,Map.of("scope",List.of(scope),"lifetime","600s"),null);
            upstream(r);
            JsonNode node=json(r);
            String value=node.path("accessToken").asText();
            java.time.Instant expires;
            try{expires=java.time.Instant.parse(node.path("expireTime").asText());}catch(RuntimeException e){throw fail(HttpStatus.BAD_GATEWAY,"Invalid Google token expiration");}
            if(value.isBlank()||!expires.isAfter(java.time.Instant.now().plusSeconds(120))||expires.isAfter(java.time.Instant.now().plusSeconds(660)))
                throw fail(HttpStatus.BAD_GATEWAY,"Invalid scoped Google credentials");
            synchronized(sheetTokens){sheetTokens.put(key,new CachedToken(value,expires));}
            return value;
        }finally{slots.release();}
    }

    @Value("${app.google.workspace-identity.pilot-enabled:false}") private boolean enabled;
    @Value("${app.google.workspace-identity.project:}") private String project;
    @Value("${app.google.workspace-identity.bootstrap-file:}") private String bootstrapFile;
    public WorkspaceGoogleIdentityService(AccessService access,ObjectMapper mapper){this.access=access;this.mapper=mapper;}
    public record Status(String state,String email){}
    public record Check(String url){}
    public record Permission(String state,String kind,String email){}
    private record Reply(int code,byte[] body){}
    private static ApiException fail(HttpStatus status,String message){return new ApiException(status,message);}
    private static String enc(String text){return URLEncoder.encode(text,StandardCharsets.UTF_8);}
    private String email(UUID w){
        if(!pilotAvailable(w)||bootstrapFile.isBlank())throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Workspace identity pilot not configured");
        try{return WorkspaceGoogleIdentityName.email(w,project);}catch(IllegalArgumentException e){throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Invalid identity project configuration");}
    }
    private synchronized String bootstrapToken(){
        try {
            if(bootstrap==null){
                Path path=Path.of(bootstrapFile);
                if(!path.isAbsolute()||Files.size(path)>65536)throw new IllegalStateException();
                byte[] config=Files.readAllBytes(path);
                // Only operator-provided federation configuration; no per-workspace key files, no ADC fallback.
                if(!"external_account".equals(mapper.readTree(config).path("type").asText()))throw new IllegalStateException();
                bootstrap=GoogleCredentials.fromStream(new java.io.ByteArrayInputStream(config)).createScoped(List.of(CLOUD));
            }
            bootstrap.refreshIfExpired();
            if(bootstrap.getAccessToken()==null)bootstrap.refresh();
            return bootstrap.getAccessToken().getTokenValue();
        }catch(Exception e){throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Dedicated Google bootstrap credentials unavailable");}
    }
    private Reply call(String url,String method,String token,Object body,String resourceKey){
        CompletableFuture<HttpResponse<byte[]>> future=null;
        try {
            var builder=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).header("Authorization","Bearer "+token).header("Accept","application/json");
            if(resourceKey!=null)builder.header("X-Goog-Drive-Resource-Keys",resourceKey);
            if("GET".equals(method))builder.GET();
            else builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)));
            future=http.sendAsync(builder.build(),info->new GoogleDriveMediaClient.BoundedSubscriber(256*1024));
            var response=future.get(22,TimeUnit.SECONDS);
            return new Reply(response.statusCode(),response.body());
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Google request interrupted");}
        catch(Exception e){throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Google identity service unavailable");}
        finally{if(future!=null&&!future.isDone())future.cancel(true);}
    }
    private JsonNode json(Reply reply){try{return mapper.readTree(reply.body());}catch(Exception e){throw fail(HttpStatus.BAD_GATEWAY,"Invalid Google response");}}
    private String marker(UUID workspace){return "socialhub-workspace:"+workspace;}
    private String accountUrl(String email){return IAM+project+"/serviceAccounts/"+enc(email);}
    private void upstream(Reply r){if(r.code()!=200)throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Google identity IAM request failed (HTTP "+r.code()+")");}
    private String verifiedUniqueId(UUID w,String email,String token){
        Reply r=call(accountUrl(email),"GET",token,null,null);
        if(r.code()==404)return null;
        upstream(r);JsonNode n=json(r);
        if(!email.equals(n.path("email").asText())||!project.equals(n.path("projectId").asText())||!marker(w).equals(n.path("description").asText())||n.path("disabled").asBoolean(false)||!n.path("uniqueId").asText().matches("[0-9]+"))
            throw fail(HttpStatus.CONFLICT,"Workspace identity does not match its dedicated account");
        return n.path("uniqueId").asText();
    }
    private boolean exists(UUID w,String email,String token){return verifiedUniqueId(w,email,token)!=null;}
    private <T>T guarded(UUID workspace,java.util.function.Supplier<T> work){
        access.owner(workspace);
        if(!slots.tryAcquire())throw fail(HttpStatus.TOO_MANY_REQUESTS,"Identity pilot busy; retry later");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            return work.get();
        }finally{slots.release();}
    }
    public Status status(UUID workspace){return guarded(workspace,()->{
        if(!pilotAvailable(workspace))return new Status("DISABLED",null);
        String email=email(workspace);
        return new Status(exists(workspace,email,bootstrapToken())?"CREATED":"NOT_CREATED",email);
    });}
    /** Called inside an admitted operation. Only owners can create; existing credentials
     * retain the caller's previously verified request/job authorization. No legacy fallback. */
    private String resolveUniqueId(UUID workspace,String account,String token,boolean createIfMissing){
        String unique=verifiedUniqueId(workspace,account,token);
        if(unique!=null||!createIfMissing)return unique;
        access.owner(workspace);
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            if(!creation.tryAcquire())throw fail(HttpStatus.TOO_MANY_REQUESTS,"Another identity is being provisioned");
            try{
                unique=verifiedUniqueId(workspace,account,token);
                if(unique!=null)return unique;
                long now=System.nanoTime();
                if(lastCreate!=0&&now-lastCreate<TimeUnit.SECONDS.toNanos(5))throw fail(HttpStatus.TOO_MANY_REQUESTS,"Provisioning rate limit; retry later");
                lastCreate=now;
                Reply r=call(IAM+project+"/serviceAccounts","POST",token,Map.of("accountId",WorkspaceGoogleIdentityName.accountId(workspace),"serviceAccount",Map.of("displayName","SocialHub Workspace","description",marker(workspace))),null);
                if(r.code()!=200&&r.code()!=201&&r.code()!=409)throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Google account creation failed (HTTP "+r.code()+")");
                // Verify the account marker even after a concurrent creation/409.
                return verifiedUniqueId(workspace,account,token);
            }finally{creation.release();}
        }
    }
    public Status provision(UUID workspace){return guarded(workspace,()->{
        String email=email(workspace),token=bootstrapToken();
        return new Status(resolveUniqueId(workspace,email,token,true)==null?"PROVISIONING":"CREATED",email);
    });}
    private String scopedToken(UUID w,String email,String scope){
        String boot=bootstrapToken();
        String unique=resolveUniqueId(w,email,boot,automaticEnabled);
        if(unique==null)throw fail(HttpStatus.CONFLICT,"Create the Workspace identity first");
        Reply r=call(TOKEN+enc(unique)+":generateAccessToken","POST",boot,Map.of("scope",List.of(scope),"lifetime","600s"),null);
        upstream(r);String token=json(r).path("accessToken").asText();
        if(token.isBlank())throw fail(HttpStatus.BAD_GATEWAY,"Google did not return scoped credentials");
        return token;
    }
    public Permission check(UUID workspace,Check req){return guarded(workspace,()->{
        String email=email(workspace);
        if(req==null||req.url()==null||req.url().length()>2048||req.url().chars().anyMatch(Character::isISOControl))throw fail(HttpStatus.BAD_REQUEST,"Invalid Google URL");
        String url=req.url().strip(),endpoint,scope,kind,key=null;
        var m=SHEET_URL.matcher(url);
        if(m.matches()){
            endpoint="https://sheets.googleapis.com/v4/spreadsheets/"+m.group(1)+"?fields=spreadsheetId";scope=SHEET;kind="SHEET";
        }else{
            DriveMediaPlan.Source src;
            try{src=DriveMediaPlan.parse(url);if(src.id()==null)throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw fail(HttpStatus.BAD_REQUEST,"Google Drive or Sheets link required");}
            endpoint="https://www.googleapis.com/drive/v3/files/"+enc(src.id())+"?supportsAllDrives=true&fields=id,mimeType,trashed,capabilities(canDownload)";
            if(src.key()!=null)key=src.id()+"/"+src.key();scope=DRIVE;kind="DRIVE";
        }
        Reply r=call(endpoint,"GET",scopedToken(workspace,email,scope),null,key);
        if(r.code()==403||r.code()==404)return new Permission("WAITING",kind,email);
        upstream(r);
        if("DRIVE".equals(kind)){
            JsonNode n=json(r);String mime=n.path("mimeType").asText();
            if(n.path("trashed").asBoolean(false)||mime.isBlank()||"application/vnd.google-apps.shortcut".equals(mime))return new Permission("UNSUPPORTED",kind,email);
            if(!DriveMediaPlan.FOLDER.equals(mime)&&!n.path("capabilities").path("canDownload").asBoolean(false))return new Permission("WAITING",kind,email);
        }
        return new Permission("READABLE",kind,email);
    });}
}
