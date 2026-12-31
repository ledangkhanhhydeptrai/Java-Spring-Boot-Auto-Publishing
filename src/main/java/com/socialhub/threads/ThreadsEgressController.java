package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/threads-egress")
public class ThreadsEgressController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccessService access;
    private final ThreadsEgressRoutes routes;
    private final ThreadsAppAvailability availability;
    public ThreadsEgressController(JdbcTemplate db,TransactionTemplate tx,AccessService access,
                                   ThreadsEgressRoutes routes,ThreadsAppAvailability availability){
        this.db=db;this.tx=tx;this.access=access;this.routes=routes;this.availability=availability;
    }
    public record Account(UUID id,String displayName,String proxyKey,String appId,String appName,
                          boolean provenIssuer,boolean publishingEligible,String eligibilityReason){}
    // Internal row only. Credentials never enter the response record.
    record AccountRow(SocialAccount account,String proxyKey){}
    private static final String ACCOUNT_FIELDS = """
        a.id,a.display_name,a.platform,a.status,a.external_account_id,a.threads_oauth_app_id,
        a.threads_oauth_grant_started_at,a.access_token_encrypted,a.token_expires_at
        """;
    private static SocialAccount readAccount(ResultSet r) throws SQLException {
        var a=new SocialAccount();
        a.id=r.getObject("id",UUID.class);
        a.displayName=r.getString("display_name");
        a.platform=r.getString("platform");
        a.status=r.getString("status");
        a.externalAccountId=r.getString("external_account_id");
        a.threadsOauthAppId=r.getString("threads_oauth_app_id");
        a.threadsOauthGrantStartedAt=r.getObject("threads_oauth_grant_started_at",OffsetDateTime.class);
        a.accessTokenEncrypted=r.getString("access_token_encrypted");
        a.tokenExpiresAt=r.getObject("token_expires_at",OffsetDateTime.class);
        return a;
    }
    public record View(boolean configValid,List<String> proxyKeys,int capacity,List<Account> accounts,
                       Map<String,ThreadsEgressRoutes.Probe> routeHealth){
        public View(boolean configValid,List<String> proxyKeys,int capacity,List<Account> accounts){
            this(configValid,proxyKeys,capacity,accounts,Map.of());
        }
    }
    public record Assign(String proxyKey,String expectedProxyKey){}
    private static ApiException conflict(String msg){return new ApiException(HttpStatus.CONFLICT,msg);}
    @GetMapping
    public View get(@PathVariable("workspaceId") UUID w){
        access.admin(w);
        var rows=db.query("SELECT "+ACCOUNT_FIELDS+"""
            ,b.proxy_key FROM social_accounts a LEFT JOIN threads_egress_bindings b ON b.account_id=a.id
            WHERE a.workspace_id=? AND a.platform='THREADS' ORDER BY a.display_name,a.id
            """,(r,n)->new AccountRow(readAccount(r),r.getString("proxy_key")),w);
        var accounts=rows.stream().map(row->{
            var a=row.account();
            var eligibility=availability.eligibility(w,a);
            return new Account(a.id,a.displayName,row.proxyKey(),eligibility.appId(),eligibility.appName(),
                    eligibility.provenIssuer(),eligibility.eligible(),eligibility.reason());
        }).toList();
        return new View(routes.configured(),routes.keys(),routes.capacity(),accounts,routes.healthSnapshot());
    }
    @GetMapping("/routes/{key}/health")
    public ThreadsEgressRoutes.Probe health(@PathVariable("workspaceId") UUID w,@PathVariable("key") String key){
        access.admin(w);
        if(!routes.known(key))throw conflict("Proxy chưa được cấu hình");
        // A credential-free diagnostic is independent of account eligibility.
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw conflict("Đang bảo trì");
            return routes.probe(key);
        }
    }
    @PutMapping("/accounts/{accountId}")
    public View assign(@PathVariable("workspaceId") UUID w,@PathVariable("accountId") UUID account,@RequestBody Assign req){
        access.admin(w);
        if(req==null || (req.proxyKey()!=null && !routes.known(req.proxyKey())))throw conflict("Proxy chưa được cấu hình bởi quản trị hạ tầng");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw conflict("Đang bảo trì");
            tx.executeWithoutResult(st->{
                var found=db.query("SELECT "+ACCOUNT_FIELDS+"""
                    FROM social_accounts a WHERE a.id=? AND a.workspace_id=? AND a.platform='THREADS' FOR UPDATE OF a
                    """,(r,n)->readAccount(r),account,w);
                if(found.size()!=1)throw conflict("Không tìm thấy tài khoản Threads");
                var keys=db.query("SELECT proxy_key FROM threads_egress_bindings WHERE account_id=?",(r,n)->r.getString(1),account);
                String old=keys.isEmpty()?null:keys.getFirst();
                if(!Objects.equals(old,req.expectedProxyKey()))throw conflict("Proxy đã thay đổi; tải lại");
                if(Objects.equals(old,req.proxyKey()))return;
                if(Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM publishing_jobs WHERE social_account_id=? AND status IN ('PROCESSING','NEEDS_REVIEW'))
                    """,Boolean.class,account)))throw conflict("Account đang đăng hoặc cần đối soát; chờ hoàn tất trước khi đổi tuyến");
                if(req.proxyKey()==null){
                    db.update("DELETE FROM threads_egress_bindings WHERE account_id=?",account);
                }else{
                    // Global per-route capacity; serialize assignments across workspaces.
                    db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended('meta-egress:'||CAST(? AS text),0))",req.proxyKey());
                    Long assigned=db.queryForObject("SELECT count(*) FROM threads_egress_bindings WHERE proxy_key=? AND account_id<>?",Long.class,req.proxyKey(),account);
                    if(assigned==null || !routes.hasCapacity(assigned))throw conflict("Proxy đã đạt giới hạn "+routes.capacity()+" tài khoản");
                    // Reuse V110 admission against the locked credential, after any capacity-lock wait.
                    // New binding and route changes require current verified eligibility.
                    // Removal above deliberately remains possible for held accounts.
                    var eligibility=availability.eligibility(w,found.getFirst());
                    if(!eligibility.eligible())throw conflict("THREADS_PROXY_ACCOUNT_INELIGIBLE: "+eligibility.reason());
                    db.update("""
                        INSERT INTO threads_egress_bindings(account_id,proxy_key) VALUES(?,?)
                        ON CONFLICT(account_id) DO UPDATE SET proxy_key=excluded.proxy_key,updated_at=now()
                        """,account,req.proxyKey());
                }
            });
            return get(w);
        }
    }
}
