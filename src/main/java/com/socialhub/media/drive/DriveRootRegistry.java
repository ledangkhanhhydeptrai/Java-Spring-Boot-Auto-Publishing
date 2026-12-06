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
        var direct=directRoots(workspace);
        var grants=grants(workspace);
        Map<String,String> statuses=new TreeMap<>();
        for(Root root:direct)statuses.put(root.rootId(),root.status());
        for(String id:grants.allowed())statuses.put(id,"APPROVED");
        for(var root:direct)if(grants.denied().contains(root.rootId()) && !"REVOKED".equals(root.status()))statuses.put(root.rootId(),"BLOCKED");
        return statuses.entrySet().stream().map(e->new Root(e.getKey(),e.getValue())).toList();
    }
    private List<Root> directRoots(UUID workspace) {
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
            if(grants(workspace).allowed().contains(root))return list(workspace);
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
                for(Root root:directRoots(workspace))current.put(root.rootId(),root.status());
                Grants grants=grants(workspace);
                Set<String> allowed=grants.allowed(), reserved=grants.denied();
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
        // One statement means no split snapshot between direct rights and delegations.
        var entries=db.query("""
            SELECT r.root_id,
              r.workspace_id=? AND r.status='APPROVED',
              r.workspace_id<>? AND r.status='APPROVED',
              r.workspace_id=? AND r.status='REVOKED',
              s.target_workspace_id IS NOT NULL AND s.revoked_at IS NULL AND r.status='APPROVED',
              s.target_workspace_id IS NOT NULL AND (s.revoked_at IS NOT NULL OR r.status<>'APPROVED')
            FROM drive_workspace_root_requests r
            LEFT JOIN drive_workspace_shared_roots s ON s.source_workspace_id=r.workspace_id
                AND s.root_id=r.root_id AND s.target_workspace_id=?
            WHERE r.status='APPROVED' OR (r.workspace_id=? AND r.status='REVOKED') OR s.target_workspace_id IS NOT NULL
            """,(rs,n)->new DriveGrantPolicy.Entry(rs.getString(1),rs.getBoolean(2),rs.getBoolean(3),rs.getBoolean(4),rs.getBoolean(5),rs.getBoolean(6)),workspace,workspace,workspace,workspace,workspace);
        var effective=DriveGrantPolicy.resolve(entries);
        return new Grants(effective.allowed(),effective.denied());
    }
}
