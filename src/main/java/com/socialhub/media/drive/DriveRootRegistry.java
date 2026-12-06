package com.socialhub.media.drive;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.maintenance.MaintenanceGate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

/** Shared service-account roots require independent operator approval. A URL is not proof of ownership. */
@Service
public class DriveRootRegistry {
    private final JdbcTemplate db;
    private final AccessService access;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    @Value("${app.media.drive-center.enabled:false}") private boolean enabled;
    public DriveRootRegistry(JdbcTemplate db, AccessService access, org.springframework.transaction.PlatformTransactionManager tm) { this.db=db; this.access=access; this.tx=new org.springframework.transaction.support.TransactionTemplate(tm); }
    private static final int MAX_BATCH = 100;
    private static final int MAX_ROOTS = 4000;
    @Value("${app.media.drive-center.workspace-id:}") private String configuredWorkspace;
    @Value("${app.media.drive-center.allowed-root-ids:}") private String configuredRoots;
    @Value("${app.media.drive-center.additional-workspace-roots:}") private String additionalRoots;
    public record Request(String url) {}
    public record BatchRequest(List<String> urls) {}
    public record BatchItem(int index, String status) {}
    public record Root(String rootId,String status) {}
    public boolean installed() {
        return Boolean.TRUE.equals(db.queryForObject("SELECT to_regclass('drive_workspace_root_requests') IS NOT NULL", Boolean.class));
    }
    private void check(UUID workspace) {
        access.owner(workspace);
        if (!enabled || !installed()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Drive registration unavailable");
    }
    public List<Root> list(UUID workspace) {
        check(workspace);
        return db.query("SELECT root_id,status FROM drive_workspace_root_requests WHERE workspace_id=? ORDER BY requested_at,root_id",(rs,n)->new Root(rs.getString(1),rs.getString(2)),workspace);
    }
    public List<Root> request(UUID workspace, Request request) {
        check(workspace);
        if(request==null || request.url()==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Drive URL required");
        String root;
        try { root=DriveMediaPlan.parse(request.url().strip()).id(); }
        catch(IllegalArgumentException e) { throw new ApiException(HttpStatus.BAD_REQUEST,"Invalid Google Drive URL"); }
        if(root==null) throw new ApiException(HttpStatus.BAD_REQUEST,"Google Drive URL required");
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            // Serialize registration for each workspace and bound the number of requests.
            return tx.execute(status -> {
            db.queryForObject("SELECT id FROM workspaces WHERE id=? FOR UPDATE", UUID.class,workspace);
            db.update("""
                INSERT INTO drive_workspace_root_requests(workspace_id,root_id,requested_by)
                SELECT ?,?,? WHERE (SELECT count(*) FROM drive_workspace_root_requests WHERE workspace_id=?)<4000
                ON CONFLICT(workspace_id,root_id) DO NOTHING
                """,workspace,root,access.userId(),workspace);
            var result=list(workspace);
            if(result.stream().noneMatch(r->r.rootId().equals(root))) throw new ApiException(HttpStatus.CONFLICT,"Drive root request limit reached");
            return result;
            });
        }
    }
    /** Owner-initiated bulk registration. Never turns a supplied URL into an approval. */
    public List<BatchItem> requestBatch(UUID workspace, BatchRequest request) {
        check(workspace);
        if(request==null || request.urls()==null || request.urls().isEmpty() || request.urls().size()>MAX_BATCH)
            throw new ApiException(HttpStatus.BAD_REQUEST,"Drive source batch must contain 1–100 URLs");
        Map<UUID,Set<String>> configured;
        try { configured=DriveWorkspaceRoots.parse(configuredWorkspace,configuredRoots,additionalRoots); }
        catch(IllegalArgumentException e) { throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Invalid Drive workspace configuration"); }
        List<String> ids=new ArrayList<>();
        for(String url:request.urls()) {
            String id=null;
            try { if(url!=null && url.length()<=2048) id=DriveMediaPlan.parse(url.strip()).id(); }
            catch(IllegalArgumentException ignored) { /* Invalid source is reported per item. */ }
            ids.add(id);
        }
        try(var lease=MaintenanceGate.tryEnter()) {
            if(lease==null)throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Maintenance in progress");
            UUID owner=access.userId();
            return tx.execute(status -> {
                db.queryForObject("SELECT id FROM workspaces WHERE id=? FOR UPDATE", UUID.class,workspace);
                Map<String,String> current=new HashMap<>();
                for(Root root:list(workspace))current.put(root.rootId(),root.status());
                Set<String> allowed=DriveRootPolicy.effective(workspace,configured,approved(workspace));
                Set<String> reserved=new HashSet<>();
                configured.forEach((id,roots)->{if(!workspace.equals(id))reserved.addAll(roots);});
                List<BatchItem> result=new ArrayList<>();
                for(int i=0;i<ids.size();i++) {
                    String id=ids.get(i), state;
                    if(id==null)state="INVALID";
                    else if(allowed.contains(id))state="APPROVED";
                    else if(reserved.contains(id))state="BLOCKED";
                    else if(current.containsKey(id))state=current.get(id).equals("APPROVED")?"BLOCKED":current.get(id);
                    else if(current.size()>=MAX_ROOTS)state="LIMIT";
                    else {
                        // The workspace lock serializes this method with single-source requests.
                        // An existing REVOKED record is never reset to PENDING.
                        db.update("INSERT INTO drive_workspace_root_requests(workspace_id,root_id,requested_by) VALUES (?,?,?) ON CONFLICT(workspace_id,root_id) DO NOTHING",workspace,id,owner);
                        state=db.queryForObject("SELECT status FROM drive_workspace_root_requests WHERE workspace_id=? AND root_id=?",String.class,workspace,id);
                        if(!"PENDING".equals(state) && !"REVOKED".equals(state))state="BLOCKED";
                        current.put(id,state);
                    }
                    result.add(new BatchItem(i,state));
                }
                return List.copyOf(result);
            });
        }
    }
    record Grants(Set<String> allowed, Set<String> denied) {}
    Grants grants(UUID workspace) {
        Map<UUID,Set<String>> configured;
        try {configured=DriveWorkspaceRoots.parse(configuredWorkspace,configuredRoots,additionalRoots);}
        catch(IllegalArgumentException e){throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"Invalid Drive workspace configuration");}
        Set<String> allowed=new HashSet<>(DriveRootPolicy.effective(workspace,configured,approved(workspace)));
        Set<String> denied=new HashSet<>();
        configured.forEach((id,roots)->{if(!id.equals(workspace))denied.addAll(roots);});
        if(installed()) denied.addAll(db.queryForList("""
            SELECT root_id FROM drive_workspace_root_requests
            WHERE (workspace_id<>? AND status='APPROVED') OR (workspace_id=? AND status='REVOKED')
            """,String.class,workspace,workspace));
        allowed.removeAll(denied);
        return new Grants(Set.copyOf(allowed),Set.copyOf(denied));
    }
    Set<String> approved(UUID workspace) {
        if(!installed()) return Set.of(); // legacy deployment compatibility
        return Set.copyOf(db.queryForList("SELECT root_id FROM drive_workspace_root_requests WHERE workspace_id=? AND status='APPROVED'",String.class,workspace));
    }
}
