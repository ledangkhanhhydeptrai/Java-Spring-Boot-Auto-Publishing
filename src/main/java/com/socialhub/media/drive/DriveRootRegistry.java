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
    public record Request(String url) {}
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
                SELECT ?,?,? WHERE (SELECT count(*) FROM drive_workspace_root_requests WHERE workspace_id=?)<100
                ON CONFLICT(workspace_id,root_id) DO NOTHING
                """,workspace,root,access.userId(),workspace);
            var result=list(workspace);
            if(result.stream().noneMatch(r->r.rootId().equals(root))) throw new ApiException(HttpStatus.CONFLICT,"Drive root request limit reached");
            return result;
            });
        }
    }
    Set<String> approved(UUID workspace) {
        if(!installed()) return Set.of(); // legacy deployment compatibility
        return Set.copyOf(db.queryForList("SELECT root_id FROM drive_workspace_root_requests WHERE workspace_id=? AND status='APPROVED'",String.class,workspace));
    }
}
