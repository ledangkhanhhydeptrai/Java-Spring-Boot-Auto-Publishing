package com.socialhub.googlesheets.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.media.drive.DriveTokenCipher;
import com.socialhub.security.AccessService;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent, opt-in report. Never writes a source Sheet or modifies publishing state. */
@Service
public class ThreadsPrivateResultSheetService {
    static final String SCOPE = "https://www.googleapis.com/auth/drive.file";
    static final int MAX_ROWS = 10000;
    static final int COLS = 9;
    static final String TAB = "Threads Results";
    static final String SHEETS = "https://sheets.googleapis.com/v4/spreadsheets";
    static final String DRIVE = "https://www.googleapis.com/drive/v3/files";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ThreadsPrivateResultSheetService.class);
    private final JdbcTemplate db;
    private final AccessService access;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper = new ObjectMapper();
    // The existing scheduler only dispatches; network I/O cannot occupy its publishing thread.
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "threads-private-result-sync"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Semaphore networkSlots = new Semaphore(3);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @Value("${app.google-sheets.private-results.enabled:false}") private boolean enabled;
    @Value("${app.google-sheets.private-results.worker-enabled:false}") private boolean workerEnabled;
    @Value("${app.google-sheets.private-results.client-id:}") private String clientId;
    @Value("${app.google-sheets.private-results.client-secret:}") private String clientSecret;
    @Value("${app.google-sheets.private-results.redirect-uri:}") private String redirectUri;
    @Value("${app.google-sheets.private-results.token-key:}") private String tokenKey;
    public ThreadsPrivateResultSheetService(JdbcTemplate db, AccessService access, PlatformTransactionManager tm) {
        this.db=db; this.access=access; this.tx=new TransactionTemplate(tm);
    }
    public record Status(boolean enabled, boolean automatic, String state, String spreadsheetUrl,
                         OffsetDateTime lastSyncedAt, int rows, String error) {}
    public record Start(String authorizationUrl, String state) {}
    public record Finish(String state, String code) {}
    private record Binding(UUID workspace, UUID connection, UUID owner, UUID generation, String state,
                           String sheetId, String refresh, String lastHash, OffsetDateTime lastSync,
                           int rows, String error) {}
    private record Pending(UUID generation, String verifier, String sheetId) {}
    private record Token(String access, String refresh) {}
    private record Key(UUID workspace, UUID connection) {}
    private record Creation(Binding binding, String accessToken) {}
    private static ApiException conflict(String m) { return new ApiException(HttpStatus.CONFLICT,m); }
    private static ApiException unavailable(String m) { return new ApiException(HttpStatus.SERVICE_UNAVAILABLE,m); }
    private static ApiException forbidden(String m) { return new ApiException(HttpStatus.FORBIDDEN,m); }
    private static ApiException bad(String m) { return new ApiException(HttpStatus.BAD_REQUEST,m); }
    private DriveTokenCipher cipher() { return new DriveTokenCipher(tokenKey); }
    private String purpose(UUID c, String suffix) { return "private-results:"+c+":"+suffix; }
    private static String random() { byte[] b=new byte[32]; RANDOM.nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    private static byte[] digest(String s) { try { return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)); } catch(Exception e){throw new IllegalStateException("SHA256 unavailable");} }
    private static String hash(String s) { return HexFormat.of().formatHex(digest(s)); }
    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
    private static String form(Map<String,String> fields) { var j=new StringJoiner("&"); fields.forEach((k,v)->j.add(enc(k)+"="+enc(v))); return j.toString(); }
    private static String challenge(String verifier) { return Base64.getUrlEncoder().withoutPadding().encodeToString(digest(verifier)); }
    private void configured() {
        if (!enabled) throw forbidden("Private result Sheets are not enabled");
        try {
            URI u=URI.create(redirectUri);
            if (!"https".equals(u.getScheme()) || u.getHost()==null || u.getUserInfo()!=null || u.getRawQuery()!=null || u.getRawFragment()!=null || !"/integrations".equals(u.getPath()) || clientId.isBlank() || clientSecret.isBlank()) throw new IllegalArgumentException();
            cipher();
        } catch(RuntimeException e){throw unavailable("Private result Google OAuth configuration incomplete");}
    }
    private final class NetworkSlot implements AutoCloseable {
        @Override public void close() { networkSlots.release(); }
    }
    private NetworkSlot networkSlot() {
        if (!networkSlots.tryAcquire()) throw unavailable("Result synchronization is busy; retry later");
        return new NetworkSlot();
    }
    private static MaintenanceGate.Lease lease() { var l=MaintenanceGate.tryEnter(); if(l==null) throw unavailable("Maintenance in progress"); return l; }
    private void requireSource(UUID w, UUID c) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM google_sheet_connections WHERE workspace_id=? AND id=?
                AND threads_isolated AND NOT writeback_enabled)
            """, Boolean.class,w,c))) throw conflict("Independent Threads connection required");
    }
    private boolean ownerStillValid(Binding b) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM workspace_members m JOIN google_sheet_connections c
              ON c.workspace_id=m.workspace_id AND c.id=? AND c.threads_isolated AND NOT c.writeback_enabled
              WHERE m.workspace_id=? AND m.user_id=? AND m.role='OWNER')
            """,Boolean.class,b.connection(),b.workspace(),b.owner()));
    }
    private boolean lockOwnerForSync(Binding b) {
        return db.query("""
            SELECT m.user_id FROM workspace_members m JOIN google_sheet_connections c
              ON c.workspace_id=m.workspace_id AND c.id=? AND c.threads_isolated AND NOT c.writeback_enabled
              WHERE m.workspace_id=? AND m.user_id=? AND m.role='OWNER' FOR SHARE OF m
            """,(r,n)->r.getObject(1,UUID.class),b.connection(),b.workspace(),b.owner()).size()==1;
    }
    private Binding binding(UUID w, UUID c, boolean lock) {
        var rows=db.query("""
            SELECT workspace_id,connection_id,owner_id,generation,state,result_spreadsheet_id,
                   refresh_cipher,last_hash,last_synced_at,last_rows,last_error
              FROM threads_private_result_sheets WHERE workspace_id=? AND connection_id=?
            """+(lock?" FOR UPDATE NOWAIT":""),(r,n)->new Binding(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getObject(3,UUID.class),r.getObject(4,UUID.class),r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getObject(9,OffsetDateTime.class),r.getInt(10),r.getString(11)),w,c);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private void requireActor(Binding b,UUID user) {
        if (b==null || !b.owner().equals(user) || !ownerStillValid(b)) throw forbidden("Result Sheet belongs to its authorizing Workspace owner");
    }
    private static boolean validId(String s) { return s!=null && s.matches("[A-Za-z0-9_-]{10,150}"); }
    private static String url(String id) { return validId(id)?"https://docs.google.com/spreadsheets/d/"+id+"/edit":null; }
    private Status statusOf(Binding b) {
        return b==null?new Status(enabled,workerEnabled,"NOT_CONNECTED",null,null,0,null):
            new Status(enabled,workerEnabled,b.state(),url(b.sheetId()),b.lastSync(),b.rows(),b.error());
    }
    public Status status(UUID w, UUID c) {
        access.owner(w); requireSource(w,c);
        Binding b=binding(w,c,false);
        if(b!=null) requireActor(b,access.userId());
        return statusOf(b);
    }
    public Start start(UUID w, UUID c) {
        access.owner(w); configured(); requireSource(w,c); UUID user=access.userId();
        try(var l=lease()) {
            UUID generation=UUID.randomUUID(); String state=random(), verifier=random();
            // Only the same owner may reconnect an existing report. An uncertain create cannot be retried blindly.
            int changed=db.update("""
                INSERT INTO threads_private_result_sheets(connection_id,workspace_id,owner_id,generation,state,state_hash,verifier_cipher,state_expires_at)
                VALUES (?,?,?,?,'PENDING',?,?,now()+interval '10 minutes')
                ON CONFLICT(connection_id) DO UPDATE SET generation=excluded.generation,state='PENDING',state_hash=excluded.state_hash,
                  verifier_cipher=excluded.verifier_cipher,state_expires_at=excluded.state_expires_at,refresh_cipher=NULL,last_error=NULL,
                  last_hash=NULL,updated_at=now()
                WHERE threads_private_result_sheets.workspace_id=excluded.workspace_id AND threads_private_result_sheets.owner_id=excluded.owner_id
                  AND threads_private_result_sheets.state NOT IN ('CREATING','CREATE_UNKNOWN')
                """,c,w,user,generation,hash(state),cipher().seal(verifier,w,generation,purpose(c,"pkce")));
            if(changed!=1) throw conflict("Report creation needs review or belongs to another owner");
            return new Start("https://accounts.google.com/o/oauth2/v2/auth?"+form(Map.of(
                "client_id",clientId,"redirect_uri",redirectUri,"response_type","code","scope",SCOPE,
                "access_type","offline","prompt","consent","state",state,"code_challenge",challenge(verifier),"code_challenge_method","S256")),state);
        }
    }
    public Status finish(UUID w, UUID c, Finish req) {
        access.owner(w); configured(); requireSource(w,c); UUID user=access.userId();
        if(req==null || req.state()==null || !req.state().matches("[A-Za-z0-9_-]{43}") || req.code()==null || req.code().isBlank() || req.code().length()>4096) throw bad("Invalid result OAuth callback");
        try(var l=lease(); var slot=networkSlot()) {
            // Consume the state in one statement, before making any external request. No replay.
            var rows=db.query("""
                WITH p AS (SELECT generation,verifier_cipher,result_spreadsheet_id FROM threads_private_result_sheets
                    WHERE workspace_id=? AND connection_id=? AND owner_id=? AND state='PENDING' AND state_hash=? AND state_expires_at>now() FOR UPDATE)
                UPDATE threads_private_result_sheets r SET state='DISCONNECTED',state_hash=NULL,verifier_cipher=NULL,state_expires_at=NULL,updated_at=now()
                FROM p WHERE r.workspace_id=? AND r.connection_id=? AND r.generation=p.generation AND r.state='PENDING'
                RETURNING p.generation,p.verifier_cipher,p.result_spreadsheet_id
                """,(r,n)->new Pending(r.getObject(1,UUID.class),r.getString(2),r.getString(3)),w,c,user,hash(req.state()),w,c);
            if(rows.size()!=1) throw conflict("Result authorization expired or was already used");
            Pending p=rows.getFirst();
            Token t;
            try {
                t=exchange(Map.of("grant_type","authorization_code","code",req.code(),"redirect_uri",redirectUri,
                    "code_verifier",cipher().open(p.verifier(),w,p.generation(),purpose(c,"pkce"))),true);
                // Reauthorization of an existing file cannot redirect data to another Google account/file.
                if(p.sheetId()!=null) verifyTarget(w,c,p.sheetId(),t.access());
            } catch(GoogleFailure e) { throw unavailable("Google authorization or result file access not confirmed; reconnect Google"); }
            access.owner(w); requireSource(w,c);
            int changed=db.update("""
                UPDATE threads_private_result_sheets SET state=?,refresh_cipher=?,last_hash=NULL,last_error=NULL,next_sync_at=now(),updated_at=now()
                WHERE workspace_id=? AND connection_id=? AND owner_id=? AND generation=? AND state='DISCONNECTED'
                """,p.sheetId()==null?"READY":"ACTIVE",cipher().seal(t.refresh(),w,p.generation(),purpose(c,"refresh")),w,c,user,p.generation());
            if(changed!=1) throw conflict("Result authorization changed; connect again");
            return status(w,c);
        }
    }
    public Status disconnect(UUID w,UUID c) {
        access.owner(w); requireSource(w,c); UUID user=access.userId();
        try(var l=lease()) {
            tx.executeWithoutResult(s->{ Binding b=binding(w,c,true); if(b==null)return; requireActor(b,user);
                if(Set.of("CREATING","CREATE_UNKNOWN").contains(b.state())) throw conflict("Uncertain file creation requires review");
                db.update("""
                    UPDATE threads_private_result_sheets SET generation=?,state='DISCONNECTED',refresh_cipher=NULL,state_hash=NULL,
                      verifier_cipher=NULL,state_expires_at=NULL,last_error=NULL,updated_at=now() WHERE workspace_id=? AND connection_id=?
                    """,UUID.randomUUID(),w,c);
            });
            return status(w,c);
        }
    }
    /** Persist CREATING before calling Google. Unknown results never auto-retry or create duplicate files. */
    public Status create(UUID w,UUID c) {
        access.owner(w); configured(); requireSource(w,c); UUID user=access.userId();
        try(var l=lease(); var slot=networkSlot()) {
            Creation creation=tx.execute(s->{Binding b=binding(w,c,true); requireActor(b,user);
                if(!"READY".equals(b.state()) || b.sheetId()!=null) throw conflict("Authorize Google or open the existing result file first");
                String token;
                try {token=refresh(b);} catch(GoogleFailure e){throw unavailable("Google result authorization unavailable; reconnect Google");}
                db.update("UPDATE threads_private_result_sheets SET state='CREATING',updated_at=now() WHERE workspace_id=? AND connection_id=?",w,c);
                return new Creation(b,token);
            });
            if(creation==null) throw unavailable("Result creation could not start");
            Binding b=creation.binding();
            try {
                if(!ownerStillValid(b)) throw forbidden("Workspace owner changed");
                JsonNode result=request("POST",SHEETS+"?fields=spreadsheetId",creation.accessToken(),Map.of(
                    "properties",Map.of("title",title(w,c)),
                    "sheets",List.of(Map.of("properties",Map.of("sheetId",0,"title",TAB,"gridProperties",Map.of("rowCount",MAX_ROWS+1,"columnCount",COLS,"frozenRowCount",1))))));
                String id=result.path("spreadsheetId").asText("");
                if(!validId(id)) throw unavailable("Google did not confirm the result file ID");
                verifyTarget(w,c,id,creation.accessToken());
                if(!ownerStillValid(b)) throw forbidden("Workspace owner changed");
                int changed=db.update("""
                    UPDATE threads_private_result_sheets SET result_spreadsheet_id=?,state='ACTIVE',last_hash=NULL,last_error=NULL,next_sync_at=now(),updated_at=now()
                    WHERE workspace_id=? AND connection_id=? AND generation=? AND state='CREATING'
                    """,id,w,c,b.generation());
                if(changed!=1) throw conflict("Report creation state changed");
            } catch(RuntimeException e) {
                // Even a lost response could have created a file. Never attempt another create automatically.
                db.update("""
                    UPDATE threads_private_result_sheets SET state='CREATE_UNKNOWN',refresh_cipher=NULL,last_error='Google file creation not confirmed; review before retry',updated_at=now()
                    WHERE workspace_id=? AND connection_id=? AND generation=? AND state='CREATING'
                    """,w,c,b.generation());
                throw unavailable("Result file creation not confirmed. Do not retry; review Google Drive before recovery.");
            }
            return status(w,c);
        }
    }
    static String title(UUID w,UUID c) { return "SocialHub Threads Results - "+w+" - "+c; }
    private void verifyTarget(UUID w,UUID c,String id,String token) {
        if(!validId(id)) throw conflict("Invalid private result file ID");
        // The destination is app-created, not a caller-supplied ID. Never write to this connection's source.
        if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM google_sheet_connections WHERE workspace_id=? AND id=? AND spreadsheet_id=?)",Boolean.class,w,c,id)))
            throw conflict("Result file cannot also be a source Sheet");
        JsonNode file=request("GET",DRIVE+"/"+id+"?fields=id,name,mimeType,ownedByMe,trashed",token,null);
        if(!id.equals(file.path("id").asText()) || !file.path("ownedByMe").asBoolean(false) || file.path("trashed").asBoolean(true)
                || !"application/vnd.google-apps.spreadsheet".equals(file.path("mimeType").asText()) || !title(w,c).equals(file.path("name").asText()))
            throw conflict("Result file owner, title or type changed; no write performed");
    }
    private static String val(String v) { return v==null?"":v; }
    static List<String> headers() { return List.of("Dòng nguồn (tham chiếu)","Import ID","Post ID","Job ID","Tài khoản Threads","Trạng thái","Lịch đăng","Đã đăng lúc","Link Threads"); }
    static String permalink(String status,String value) {
        if(!"PUBLISHED".equals(status)||value==null||value.length()>2048) return "";
        try { URI u=URI.create(value); return "https".equals(u.getScheme()) && u.getUserInfo()==null && u.getPort()==-1 && Set.of("www.threads.com","www.threads.net").contains(u.getHost()) && u.getPath()!=null && u.getPath().contains("/post/")?value:""; }
        catch(RuntimeException e){return "";}
    }
    private List<List<String>> rows(Binding b) {
        // Include only linked imports and posts belonging to this workspace. Status comes exclusively from its Threads jobs.
        var data=db.query("""
            WITH staged AS (
                SELECT content, min(source_row_number) AS source_row FROM google_sheet_staged_rows
                WHERE connection_id=? AND present_in_sheet GROUP BY content HAVING count(*)=1
            )
            SELECT COALESCE(CASE WHEN run.id IS NOT NULL THEN m.source_row END, sr.source_row),e.id,p.id,j.id,j.display_name,
                   COALESCE(j.status,'IMPORTED'),j.scheduled_at,j.published_at,
                   CASE WHEN nullif(btrim(j.external_post_id),'') IS NOT NULL AND j.published_at IS NOT NULL THEN j.published_url END
            FROM google_sheet_import_links l
            JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
            JOIN social_accounts origin ON origin.id=e.social_account_id AND origin.workspace_id=l.workspace_id AND origin.platform='THREADS'
            JOIN excel_import_rows er ON er.import_id=e.id
            JOIN posts p ON p.id=er.post_id AND p.workspace_id=l.workspace_id
            LEFT JOIN staged sr ON sr.content=p.content
            LEFT JOIN LATERAL (SELECT job.id,job.status,job.scheduled_at,job.published_at,job.published_url,job.external_post_id,a.display_name
                FROM publishing_jobs job JOIN social_accounts a ON a.id=job.social_account_id AND a.workspace_id=p.workspace_id AND a.platform='THREADS'
                WHERE job.post_id=p.id) j ON TRUE
            LEFT JOIN threads_sheet_auto_jobs m ON m.job_id=j.id AND m.import_id=e.id
            LEFT JOIN threads_sheet_auto_runs run ON run.id=m.run_id AND run.workspace_id=l.workspace_id AND run.connection_id=l.connection_id
            WHERE l.workspace_id=? AND l.connection_id=? AND l.enabled
              AND (er.processing_status IS NULL OR er.processing_status NOT LIKE 'SKIPPED_%')
            ORDER BY e.id,er.source_row_number,j.id LIMIT 10001
            """,(r,n)->List.of(val(r.getString(1)),r.getString(2),r.getString(3),val(r.getString(4)),val(r.getString(5)),r.getString(6),val(r.getString(7)),val(r.getString(8)),permalink(r.getString(6),r.getString(9))),b.connection(),b.workspace(),b.connection());
        if(data.size()>MAX_ROWS) throw conflict("Result exceeds 10000 rows; no partial overwrite");
        var all=new ArrayList<List<String>>(); all.add(headers()); all.addAll(data); return List.copyOf(all);
    }
    static Map<String,Object> updateBody(List<List<String>> rows) {
        if(rows.isEmpty()||rows.size()>MAX_ROWS+1||rows.stream().anyMatch(r->r.size()!=COLS)) throw new IllegalArgumentException("Invalid report bounds");
        // Explicit stringValue (not formulaValue) protects against spreadsheet formula injection.
        var values=rows.stream().map(r->Map.of("values",r.stream().map(v->Map.of("userEnteredValue",Map.of("stringValue",v))).toList())).toList();
        // UpdateCells with a fixed range clears trailing stale values atomically, but does not modify formatting/other tabs.
        return Map.of("requests",List.of(Map.of("updateCells",Map.of("range",Map.of("sheetId",0,"startRowIndex",0,"endRowIndex",MAX_ROWS+1,"startColumnIndex",0,"endColumnIndex",COLS),"rows",values,"fields","userEnteredValue"))));
    }
    public Status syncNow(UUID w,UUID c) {
        access.owner(w); configured(); requireSource(w,c); UUID user=access.userId();
        try(var l=lease(); var slot=networkSlot()) { sync(w,c,user,true); return status(w,c); }
    }
    private void sync(UUID w,UUID c,UUID user,boolean force) {
        // Lock only this report record, not the Sheet connection or publishing job rows.
        tx.executeWithoutResult(s->{
            Binding b=binding(w,c,true);
            if(user!=null) requireActor(b,user);
            if(b==null || !"ACTIVE".equals(b.state())) {if(force)throw conflict("Create or reconnect the private result Sheet first");return;}
            if(!lockOwnerForSync(b)) { disableForReauth(b,"Workspace owner changed"); return; }
            try {
                var data=rows(b);
                String h=hash(mapper.writeValueAsString(data));
                if(force || b.error()!=null || !h.equals(b.lastHash())) {
                    String token=refresh(b);
                    verifyTarget(w,c,b.sheetId(),token);
                    // Confirm the expected dedicated tab and bounds before writing.
                    JsonNode meta=request("GET",SHEETS+"/"+b.sheetId()+"?fields=sheets(properties(sheetId,title,gridProperties(rowCount,columnCount)))",token,null);
                    int matches=0;
                    for(JsonNode sheet:meta.path("sheets")) {
                        JsonNode p=sheet.path("properties");
                        if(p.path("sheetId").asInt(-1)==0 && TAB.equals(p.path("title").asText()) && p.path("gridProperties").path("rowCount").asInt()>=MAX_ROWS+1 && p.path("gridProperties").path("columnCount").asInt()>=COLS)matches++;
                    }
                    if(matches!=1 || !ownerStillValid(b)) throw conflict("Result tab or owner changed; no write performed");
                    request("POST",SHEETS+"/"+b.sheetId()+":batchUpdate",token,updateBody(data));
                    db.update("""
                        UPDATE threads_private_result_sheets SET last_hash=?,last_rows=?,last_synced_at=now(),last_error=NULL,next_sync_at=now()+interval '5 minutes',updated_at=now()
                        WHERE workspace_id=? AND connection_id=? AND generation=?
                        """,h,data.size()-1,w,c,b.generation());
                } else db.update("UPDATE threads_private_result_sheets SET next_sync_at=now()+interval '5 minutes' WHERE workspace_id=? AND connection_id=?",w,c);
            } catch(GoogleFailure e) {
                if(e.code==401 || e.code==403 || e.code==404 || e.oauthRejected) disableForReauth(b,"Google access unavailable; reconnect result Sheet");
                else failure(b,"Google result sync temporarily unavailable; retry later");
            } catch(Exception e) {
                failure(b,"Result sync blocked; verify report file, bounds and access");
            }
        });
    }
    private void disableForReauth(Binding b,String msg) {
        db.update("UPDATE threads_private_result_sheets SET state='REAUTH_REQUIRED',refresh_cipher=NULL,last_error=?,updated_at=now() WHERE workspace_id=? AND connection_id=? AND generation=?",msg,b.workspace(),b.connection(),b.generation());
    }
    private void failure(Binding b,String msg) {
        db.update("UPDATE threads_private_result_sheets SET last_error=?,next_sync_at=now()+interval '15 minutes',updated_at=now() WHERE workspace_id=? AND connection_id=? AND generation=?",msg,b.workspace(),b.connection(),b.generation());
    }
    @Scheduled(fixedDelayString="${app.google-sheets.private-results.poll-ms:60000}",initialDelayString="${app.google-sheets.private-results.initial-delay-ms:90000}")
    public void scheduled() {
        if(!enabled||!workerEnabled||!queued.compareAndSet(false,true)) return;
        try {
            worker.execute(()-> {try {poll();} finally {queued.set(false);}});
        } catch(RejectedExecutionException e) { queued.set(false); }
    }
    @PreDestroy public void stopWorker() { worker.shutdownNow(); }
    private void poll() {
        try { configured(); } catch(RuntimeException e){return;}
        try(var l=MaintenanceGate.tryEnter()) {
            if(l==null)return;
            var keys=db.query("SELECT workspace_id,connection_id FROM threads_private_result_sheets WHERE state='ACTIVE' AND next_sync_at<=now() ORDER BY next_sync_at,connection_id LIMIT 1",(r,n)->new Key(r.getObject(1,UUID.class),r.getObject(2,UUID.class)));
            for(Key k:keys) {
                try(var slot=networkSlot()) {sync(k.workspace(),k.connection(),null,false);} catch(RuntimeException e){LOG.warn("Private result sync deferred for connection {}",k.connection());}
            }
        } catch(RuntimeException e){LOG.warn("Private result worker deferred");}
    }
    private String refresh(Binding b) {
        if(b.refresh()==null) throw forbidden("Result authorization required");
        Token t=exchange(Map.of("grant_type","refresh_token","refresh_token",cipher().open(b.refresh(),b.workspace(),b.generation(),purpose(b.connection(),"refresh"))),false);
        if(!t.refresh().isBlank()) {
            int changed=db.update("UPDATE threads_private_result_sheets SET refresh_cipher=?,updated_at=now() WHERE workspace_id=? AND connection_id=? AND generation=?",cipher().seal(t.refresh(),b.workspace(),b.generation(),purpose(b.connection(),"refresh")),b.workspace(),b.connection(),b.generation());
            if(changed!=1)throw conflict("Result authorization changed");
        }
        return t.access();
    }
    private Token exchange(Map<String,String> extra,boolean initial) {
        var params=new HashMap<>(extra);params.put("client_id",clientId);params.put("client_secret",clientSecret);
        HttpRequest req=HttpRequest.newBuilder(URI.create("https://oauth2.googleapis.com/token")).timeout(Duration.ofSeconds(12))
            .header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form(params))).build();
        JsonNode json=send(req,true);
        String access=json.path("access_token").asText(""), refresh=json.path("refresh_token").asText(""), scope=json.path("scope").asText("");
        if(access.isBlank()||access.length()>16384||refresh.length()>16384||!"Bearer".equalsIgnoreCase(json.path("token_type").asText())||json.path("expires_in").asLong(0)<1
            || (initial && refresh.isBlank()) || ((initial||!scope.isBlank()) && !SCOPE.equals(scope.strip())))
            throw forbidden("Google did not grant the requested limited offline result-file access");
        return new Token(access,refresh);
    }
    private JsonNode request(String method,String url,String token,Object body) {
        try {
            var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(12)).header("Authorization","Bearer "+token);
            if(body==null) req.GET(); else {
                byte[] data=mapper.writeValueAsBytes(body);
                if(data.length>8*1024*1024) throw conflict("Result payload too large");
                req.header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofByteArray(data));
            }
            return send(req.build(),false);
        } catch(GoogleFailure|ApiException e){throw e;} catch(Exception e){throw unavailable("Google result request unavailable");}
    }
    private static final class GoogleFailure extends RuntimeException {
        final int code; final boolean oauthRejected;
        GoogleFailure(int code,boolean oauthRejected){super("Google result request failed");this.code=code;this.oauthRejected=oauthRejected;}
    }
    private JsonNode send(HttpRequest req,boolean oauth) {
        var f=http.sendAsync(req,info->new Bounded(1024*1024));
        try {
            var res=f.get(12,TimeUnit.SECONDS);
            if(res.statusCode()<200||res.statusCode()>=300) throw new GoogleFailure(res.statusCode(),oauth&&res.statusCode()==400);
            return mapper.readTree(res.body());
        } catch(GoogleFailure e){throw e;} catch(InterruptedException e){f.cancel(true);Thread.currentThread().interrupt();throw unavailable("Google result request interrupted");}
        catch(Exception e){f.cancel(true);throw unavailable("Google result request unavailable");}
    }
    private static final class Bounded implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body=new CompletableFuture<>();
        private final ByteArrayOutputStream out=new ByteArrayOutputStream(); private final int limit;
        private Flow.Subscription subscription;
        Bounded(int limit){this.limit=limit;}
        public CompletionStage<byte[]> getBody(){return body;}
        public void onSubscribe(Flow.Subscription s){if(subscription!=null){s.cancel();return;}subscription=s;s.request(1);}
        public void onNext(List<ByteBuffer> list){
            if(body.isDone())return;
            try{for(ByteBuffer b:list){if((long)out.size()+b.remaining()>limit)throw new IllegalStateException();byte[] a=new byte[b.remaining()];b.get(a);out.writeBytes(a);}subscription.request(1);}
            catch(RuntimeException e){subscription.cancel();body.completeExceptionally(e);}
        }
        public void onError(Throwable e){body.completeExceptionally(e);}
        public void onComplete(){body.complete(out.toByteArray());}
    }
}
