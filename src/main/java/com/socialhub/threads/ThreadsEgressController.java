package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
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
    public ThreadsEgressController(JdbcTemplate db,TransactionTemplate tx,AccessService access,ThreadsEgressRoutes routes){
        this.db=db;this.tx=tx;this.access=access;this.routes=routes;
    }
    public record Account(UUID id,String displayName,String platform,String proxyKey){}
    public record View(boolean configValid,List<String> proxyKeys,int capacity,List<Account> accounts){}
    public record Assign(String proxyKey,String expectedProxyKey){}
    private static ApiException conflict(String msg){return new ApiException(HttpStatus.CONFLICT,msg);}
    @GetMapping
    public View get(@PathVariable("workspaceId") UUID w){
        access.admin(w);
        var accounts=db.query("""
            SELECT a.id,a.display_name,a.platform,b.proxy_key FROM social_accounts a LEFT JOIN threads_egress_bindings b ON b.account_id=a.id
            WHERE a.workspace_id=? AND a.platform IN ('THREADS','FACEBOOK_PAGE') ORDER BY a.display_name,a.id
            """,(r,n)->new Account(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4)),w);
        return new View(routes.configured(),routes.keys(),routes.capacity(),accounts);
    }
    @GetMapping("/routes/{key}/health")
    public ThreadsEgressRoutes.Probe health(@PathVariable("workspaceId") UUID w,@PathVariable("key") String key,@RequestParam(defaultValue="THREADS") String platform){
        access.admin(w);
        if(!routes.known(key))throw conflict("Proxy chưa được cấu hình");
        if(!List.of("THREADS","FACEBOOK_PAGE").contains(platform))throw conflict("Nền tảng chưa hỗ trợ");
        return routes.probe(key,platform);
    }
    @PutMapping("/accounts/{accountId}")
    public View assign(@PathVariable("workspaceId") UUID w,@PathVariable("accountId") UUID account,@RequestBody Assign req){
        access.admin(w);
        if(req==null || (req.proxyKey()!=null && !routes.known(req.proxyKey())))throw conflict("Proxy chưa được cấu hình bởi quản trị hạ tầng");
        try(var lease=MaintenanceGate.tryEnter()){
            if(lease==null)throw conflict("Đang bảo trì");
            tx.executeWithoutResult(st->{
                var found=db.query("""
                    SELECT id FROM social_accounts WHERE id=? AND workspace_id=? AND platform IN ('THREADS','FACEBOOK_PAGE') FOR UPDATE
                    """,(r,n)->r.getObject(1,UUID.class),account,w);
                if(found.size()!=1)throw conflict("Không tìm thấy tài khoản Meta");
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
