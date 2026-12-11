package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.grouppublishingtask.dispatch.UnipileAccountService;
import com.socialhub.grouppublishingtask.dispatch.UnipileManualPublishService;
import com.socialhub.maintenance.MaintenanceGate;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Admin-scoped Group selection and permission verification; never creates a task or publishes. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/google-sheets/company/group")
public class CompanySheetGroupController {
    private final AccessService access;
    private final JdbcTemplate db;
    private final CompanySheetSourceService sources;
    private final UnipileAccountService accounts;
    private final UnipileManualPublishService publisher;
    private final Semaphore checks=new Semaphore(1);
    public CompanySheetGroupController(AccessService access, JdbcTemplate db, CompanySheetSourceService sources,
            UnipileAccountService accounts, UnipileManualPublishService publisher) {
        this.access=access;this.db=db;this.sources=sources;this.accounts=accounts;this.publisher=publisher;
    }
    public record Group(UUID id,String name) {}
    public record Account(String id,String name,String status,boolean locked,boolean paused,boolean eligible,boolean admin,String verification) {}
    public record Readiness(UUID sourceId,UUID groupId,boolean transportConfigured,int checked,int eligible,
                            boolean truncated,boolean dispatchIntegrated,boolean writebackIntegrated,List<Account> accounts) {}
    @GetMapping("/destinations")
    public List<Group> destinations(@PathVariable UUID workspaceId) {
        access.admin(workspaceId);
        return List.copyOf(db.query("SELECT id,name FROM public.facebook_groups WHERE workspace_id=? ORDER BY name,id",
                (rs,n)->new Group(rs.getObject(1,UUID.class),rs.getString(2)),workspaceId));
    }
    @PostMapping("/{sourceId}/check-access")
    public Readiness check(@PathVariable UUID workspaceId,@PathVariable UUID sourceId) {
        access.admin(workspaceId);
        var source=sources.get(workspaceId,sourceId);
        if (!"FACEBOOK_GROUP".equals(source.targetPlatform()) || source.facebookGroupId()==null)
            throw new ApiException(HttpStatus.BAD_REQUEST,"Nguồn Sheet không có đích Facebook Group");
        if (!checks.tryAcquire()) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,"Đang kiểm tra quyền Group");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Đang bảo trì");
            UUID group=source.facebookGroupId();
            // Existing provider scope validates workspace grants. No new grant or account is created.
            boolean configured=publisher.config(workspaceId).enabled();
            // Use existing granted/cache entries. Each checkGroup call refreshes live account and membership.
            var pool=accounts.list(workspaceId);
            var results=new ArrayList<Account>();
            int checked=0,eligible=0;
            for(var a:pool.stream().limit(10).toList()) {
                if(a.paused()) {
                    results.add(new Account(a.id(),a.name(),a.status(),a.locked(),true,false,false,"PAUSED"));continue;
                }
                if(!configured) {
                    results.add(new Account(a.id(),a.name(),a.status(),a.locked(),false,false,false,"TRANSPORT_DISABLED"));continue;
                }
                try {
                    checked++;
                    var membership=accounts.checkGroup(workspaceId,group,a.id());
                    boolean allowed=membership.eligible()&&membership.admin();
                    if(allowed)eligible++;
                    results.add(new Account(a.id(),a.name(),a.status(),a.locked(),false,allowed,membership.admin(),allowed?"VERIFIED":"NOT_ELIGIBLE"));
                } catch(ApiException e) {
                    results.add(new Account(a.id(),a.name(),a.status(),a.locked(),false,false,false,"CHECK_FAILED"));
                    // Respect rate limits/provider errors; do not continue calling for the rest of the pool.
                    break;
                }
            }
            return new Readiness(sourceId,group,configured,checked,eligible,results.size()<pool.size(),true,true,List.copyOf(results));
        } finally {checks.release();}
    }
}
