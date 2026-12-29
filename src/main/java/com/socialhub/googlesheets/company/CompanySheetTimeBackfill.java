package com.socialhub.googlesheets.company;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.googlesheets.company.CompanySheetDispatchGuard.Row;
import com.socialhub.googlesheets.company.CompanySheetWritebackGrid.Grid;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Only called under the authorized Threads dispatch lease. No job creation or publishing. */
@Component
final class CompanySheetTimeBackfill {
    enum Result { SKIPPED, REVIEW, WRITTEN }
    private static final DateTimeFormatter VN=DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm:ss",Locale.ROOT)
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final CompanySheetDispatchGuard guard;
    private final CompanySheetWritebackGoogle google;
    private final ObjectMapper json;
    private final String key;
    private final boolean enabled;
    private final Set<UUID> denied=new HashSet<>();
    private final Map<UUID,Instant> next=new LinkedHashMap<>();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    CompanySheetTimeBackfill(JdbcTemplate db,TransactionTemplate tx,CompanySheetDispatchGuard guard,
            CompanySheetWritebackGoogle google,ObjectMapper json,@Value("${app.threads.token-key:}") String key,
            @Value("${app.company-sheet.threads.time-backfill.enabled:true}") boolean enabled){
        this.db=db;this.tx=tx;this.guard=guard;this.google=google;this.json=json;this.key=key;this.enabled=enabled;
    }

    private synchronized boolean reserve(UUID post){
        Instant now=Instant.now();
        if(now.isBefore(next.getOrDefault(post,Instant.EPOCH))) return false;
        next.remove(post);
        next.put(post,now.plus(Duration.ofMinutes(30)));
        if(next.size()>10000) next.remove(next.keySet().iterator().next());
        return true;
    }

    Result repair(Row r){
        if(!enabled || !"THREADS".equals(r.platform()) || !reserve(r.post())) return Result.SKIPPED;
        String reason="NO_VERIFIED_MATCH";
        try {
            String token=google.token(r.workspace());
            Grid before=google.read(r.spreadsheet(),r.gid(),r.number(),token);
            if(!candidate(r,before)) return review(r,"CELL_NOT_EMPTY_OR_SOURCE_CHANGED");
            String link=before.row().get(11).strip();
            String path=URI.create(link).getRawPath();
            String user=path.substring(2,path.indexOf("/post/"));
            var accounts=historyAccounts(r.workspace(),user);
            if(accounts.size()!=1) return review(r,"ACCOUNT_UNAVAILABLE_OR_AMBIGUOUS");
            var account=accounts.getFirst();
            var timestamp=lookup(account,path,r.content());
            if(timestamp.isEmpty()) return review(r,reason);
            String value=VN.format(timestamp.get());
            boolean written=Boolean.TRUE.equals(tx.execute(status->{
                if(!guard.draft(r.source(),r.number(),true).equals(r)) return false;
                try{
                    var fresh=google.read(r.spreadsheet(),r.gid(),r.number(),token);
                    if(!fresh.equals(before) || !candidate(r,fresh)) return false;
                    google.write(r.workspace(),r.spreadsheet(),r.gid(),r.number(),Map.of("M"+r.number(),value),fresh,token);
                    var after=google.read(r.spreadsheet(),r.gid(),r.number(),token);
                    var expected=new ArrayList<>(fresh.row());
                    expected.set(12,value);
                    return expected.equals(after.row()) && fresh.layout().equals(after.layout()) && fresh.header().equals(after.header())
                            && fresh.formulas().equals(after.formulas());
                }catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
                catch(java.io.IOException e){return false;}
            }));
            if(!written) return review(r,"RECHECK_OR_WRITE_UNCONFIRMED");
            LoggerFactory.getLogger(getClass()).info("Sheet time backfill source={} row={} state=WRITTEN",r.source(),r.number());
            return Result.WRITTEN;
        }catch(InterruptedException e){Thread.currentThread().interrupt();reason="INTERRUPTED";}
        catch(Exception e){reason=e.getClass().getSimpleName();}
        return review(r,reason);
    }

    private Result review(Row r,String reason){
        LoggerFactory.getLogger(getClass()).warn("Sheet time backfill source={} row={} state=REVIEW reason={}",r.source(),r.number(),reason);
        return Result.REVIEW;
    }
    static boolean candidate(Row r,Grid grid){
        CompanySheetRows.validateHeader(grid.header());
        return "THREADS".equals(r.platform()) && grid.emptyTimeCell() && !grid.timeReady()
            && grid.timeMode()==CompanySheetWritebackGrid.TimeMode.LITERAL && !grid.formulas().contains(12)
            && grid.row().get(12).isEmpty()
            && CompanySheetCompletedDraftRules.check(r.number(),r.fingerprint(),r.content(),grid.row(),
                grid.unsafePublishResultFormula(),false,false)==CompanySheetCompletedDraftRules.Decision.INVALID_TIME;
    }

    record HistoryTime(String state,String time){}
    private List<Account> historyAccounts(UUID workspace,String user){
        return db.query("""
                SELECT a.id,a.external_account_id,a.access_token_encrypted FROM social_accounts a
                WHERE a.workspace_id=? AND a.platform='THREADS' AND a.status='CONNECTED'
                  AND lower(btrim(a.display_name))=lower(?) AND a.token_expires_at>now()
                  AND a.external_account_id ~ '^[0-9]+$' AND a.access_token_encrypted IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                        AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')) LIMIT 2
                """,(rs,n)->new Account(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3)),workspace,user);
    }
    HistoryTime history(UUID workspace,String path,String content)throws Exception{
        if(!enabled)return new HistoryTime("DISABLED",null);
        String user=path.substring(2,path.indexOf("/post/"));
        var accounts=historyAccounts(workspace,user);
        if(accounts.size()!=1)return new HistoryTime("ACCOUNT",null);
        try{
            var at=lookup(accounts.getFirst(),path,content);
            return at.isPresent()?new HistoryTime("READY",VN.format(at.get())):new HistoryTime("NO_MATCH",null);
        }catch(InterruptedException e){throw e;}
        catch(Exception e){return new HistoryTime("PROVIDER",null);}
    }
    private static final class Account {
        final UUID id;
        final String external,encrypted;
        Account(UUID id,String external,String encrypted){this.id=id;this.external=external;this.encrypted=encrypted;}
    }
    // Same aesgcm:v1 envelope as ThreadsTokenStorage. Never send tokens to a Sheet URL.
    private String bearer(String encrypted) throws Exception {
        if(!encrypted.startsWith("aesgcm:v1:")) throw new IllegalArgumentException();
        byte[] packed=Base64.getDecoder().decode(encrypted.substring("aesgcm:v1:".length()));
        byte[] secret=Base64.getDecoder().decode(key);
        if(secret.length!=32 || packed.length<29) throw new IllegalArgumentException();
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(secret,"AES"),new GCMParameterSpec(128,packed,0,12));
        return new String(cipher.doFinal(packed,12,packed.length-12),StandardCharsets.UTF_8);
    }
    private Optional<Instant> lookup(Account account,String path,String content)throws Exception{
        synchronized(denied){if(denied.contains(account.id)) return Optional.empty();}
        String token=bearer(account.encrypted);
        String cursor="";
        Set<String> visited=new HashSet<>();
        long end=System.nanoTime()+Duration.ofSeconds(12).toNanos();
        for(int page=0;page<8;page++){
            long remaining=end-System.nanoTime();
            if(remaining<=0) break;
            var url="https://graph.threads.net/v1.0/"+account.external+
                    "/threads?fields=id,text,permalink,timestamp&limit=50"+
                    (cursor.isEmpty()?"":"&after="+URLEncoder.encode(cursor,StandardCharsets.UTF_8));
            var req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofNanos(remaining))
                    .header("Authorization","Bearer "+token).GET().build();
            var response=http.send(req,HttpResponse.BodyHandlers.ofString());
            int code=response.statusCode();
            if(code==401 || code==403 || code==429) synchronized(denied){denied.add(account.id);}
            if(code!=200) throw new java.io.IOException("Threads lookup rejected");
            JsonNode doc=json.readTree(response.body());
            if(!doc.path("data").isArray()) break;
            for(JsonNode item:doc.path("data")){
                var match=match(item,path,content);
                if(match.isPresent()) return match;
            }
            if(doc.path("paging").path("next").asText("").isBlank()) break;
            cursor=doc.path("paging").path("cursors").path("after").asText("");
            if(cursor.isBlank() || cursor.length()>2048 || !visited.add(cursor)) break;
        }
        return Optional.empty();
    }
    static Optional<Instant> match(JsonNode item,String path,String content){
        try {
            String link=item.path("permalink").asText("");
            if(!item.path("id").asText("").matches("[0-9]+") || content.isBlank()
                    || !content.equals(item.path("text").asText(""))
                    || !CompanySheetCompletedDraftRules.threadsPermalink(link)
                    || !path.replaceFirst("/$","").equals(URI.create(link).getRawPath().replaceFirst("/$","")))
                return Optional.empty();
            var iso=item.path("timestamp").asText("").replaceFirst("([+-][0-9]{2})([0-9]{2})$","$1:$2");
            Instant at=OffsetDateTime.parse(iso).toInstant();
            return at.isAfter(Instant.EPOCH) && !at.isAfter(Instant.now()) ? Optional.of(at) : Optional.empty();
        }catch(DateTimeException | IllegalArgumentException ex){return Optional.empty();}
    }
}
