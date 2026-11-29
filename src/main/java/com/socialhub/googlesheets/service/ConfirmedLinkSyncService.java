package com.socialhub.googlesheets.service;

import com.socialhub.common.ApiException;
import com.socialhub.grouppublishingtask.excel.GroupWritebackTargetService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Independent, opt-in writeback scheduler. Never calls a publishing service.
 */
@Service
@ConditionalOnProperty(prefix = "app.runtime", name = "role", havingValue = "api", matchIfMissing = true)
public class ConfirmedLinkSyncService {
    private static final Logger log = LoggerFactory.getLogger(ConfirmedLinkSyncService.class);
    private final JdbcTemplate db;
    private final GoogleSheetsWritebackService links;
    private final GroupWritebackTargetService groups;
    private final TransactionTemplate tx;
    private final boolean legacyWorkers;

    public ConfirmedLinkSyncService(JdbcTemplate db, GoogleSheetsWritebackService links,
                                    GroupWritebackTargetService groups, PlatformTransactionManager manager,
                                    @Value("${app.google-sheets.writeback-worker-enabled:false}") boolean oldHi,
                                    @Value("${app.group.writeback.enabled:false}") boolean oldL) {
        this.db = db;
        this.links = links;
        this.groups = groups;
        this.tx = new TransactionTemplate(manager);
        this.legacyWorkers = oldHi || oldL;
    }

    public record Status(UUID connectionId, boolean enabled, boolean canStart,
                         String lastState, OffsetDateTime lastRunAt,
                         int hiWritten, int lWritten, int conflicts) {
    }

    private record Run(UUID id, UUID workspace, long revision, int cursor) {
    }

    private boolean exists(UUID w, UUID c) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM google_sheet_connections WHERE workspace_id=? AND id=?)", Boolean.class, w, c));
    }

    private boolean allowed(UUID w, UUID c) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM google_sheet_connections c
                  WHERE c.workspace_id=? AND c.id=? AND c.sync_status='SYNCED' AND c.writeback_enabled
                    AND EXISTS(SELECT 1 FROM google_sheet_import_links l WHERE l.connection_id=c.id AND l.workspace_id=c.workspace_id AND l.enabled))
                """, Boolean.class, w, c));
    }

    public Status status(UUID w, UUID c) {
        if (!exists(w, c)) throw new ApiException(HttpStatus.NOT_FOUND, "Sheet not found in workspace");
        boolean canStart = !legacyWorkers && allowed(w, c);
        var rows = db.query("""
                SELECT enabled,last_state,last_run_at,last_hi_written,last_l_written,last_conflicts
                  FROM confirmed_link_sync WHERE workspace_id=? AND connection_id=?
                """, (r, n) -> new Status(c, r.getBoolean(1), canStart, r.getString(2), r.getObject(3, OffsetDateTime.class), r.getInt(4), r.getInt(5), r.getInt(6)), w, c);
        return rows.isEmpty() ? new Status(c, false, canStart, "NOT_RUN", null, 0, 0, 0) : rows.getFirst();
    }

    public Status set(UUID w, UUID c, boolean enable) {
        if (!exists(w, c)) throw new ApiException(HttpStatus.NOT_FOUND, "Sheet not found in workspace");
        if (enable && (legacyWorkers || !allowed(w, c)))
            throw new ApiException(HttpStatus.CONFLICT, "Sheet chưa được cấp quyền writeback hoặc worker writeback cũ còn bật.");
        db.update("""
                INSERT INTO confirmed_link_sync(connection_id,workspace_id,enabled,revision,last_state)
                VALUES (?,?,?,1,?)
                ON CONFLICT(connection_id) DO UPDATE SET enabled=EXCLUDED.enabled,revision=confirmed_link_sync.revision+1,
                    last_state=EXCLUDED.last_state,updated_at=NOW()
                WHERE confirmed_link_sync.workspace_id=EXCLUDED.workspace_id
                """, c, w, enable, enable ? "WAITING" : "PAUSED");
        return status(w, c);
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 120000)
    public void tick() {
        if (legacyWorkers) return;
        // An explicit DB opt-in is required even on restart. Serialize the selected Sheet across API instances.
        Run[] selected = new Run[1];
        try {
            tx.executeWithoutResult(s -> {
                var rows = db.query("""
                        SELECT connection_id,workspace_id,revision,cursor_row FROM confirmed_link_sync
                        WHERE enabled AND (last_run_at IS NULL OR last_run_at <= NOW()-INTERVAL '2 minutes')
                        ORDER BY last_run_at NULLS FIRST, connection_id LIMIT 1 FOR UPDATE SKIP LOCKED
                        """, (r, n) -> new Run(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getLong(3), r.getInt(4)));
                if (rows.isEmpty()) return;
                var run = rows.getFirst();
                selected[0] = run;
                if (!allowed(run.workspace(), run.id())) {
                    finish(run, false, "PERMISSION_CHANGED", run.cursor(), 0, 0, 0);
                    return;
                }
                var hi = links.syncConfirmedLinks(run.workspace(), run.id(), run.cursor());
                // The existing Group service checks the saved, enabled binding and locks it before writing L.
                var group = groups.run(run.id());
                int blocked = hi.report().conflicts() + (group == null ? 0 : group.blocked());
                boolean review = blocked > 0 || !hi.report().errors().isEmpty();
                finish(run, !review, review ? "REVIEW_REQUIRED" : "OK", hi.cursor(), hi.report().written(), group == null ? 0 : group.written(), blocked);
            });
        } catch (RuntimeException failure) {
            log.warn("Confirmed link sync stopped: {}", failure.getClass().getSimpleName());
            Run run = selected[0];
            if (run != null) {
                // No retry in the same cycle. A subsequent explicit restart re-reads live links.
                try {
                    db.update("""
                            UPDATE confirmed_link_sync SET enabled=FALSE,last_state='ERROR_REVIEW',last_run_at=NOW(),updated_at=NOW(),revision=revision+1
                            WHERE connection_id=? AND workspace_id=? AND revision=? AND enabled
                            """, run.id(), run.workspace(), run.revision());
                } catch (RuntimeException ignored) {
                    log.warn("Unable to record link sync error; check database before resuming");
                }
            }
        }
    }

    private void finish(Run run, boolean enable, String state, int cursor, int hi, int l, int conflicts) {
        db.update("""
                UPDATE confirmed_link_sync SET enabled=?,last_state=?,cursor_row=?,last_hi_written=?,last_l_written=?,last_conflicts=?,
                  last_run_at=NOW(),updated_at=NOW(),revision=revision+1
                WHERE connection_id=? AND workspace_id=? AND revision=?
                """, enable, state, cursor, hi, l, conflicts, run.id(), run.workspace(), run.revision());
    }
}
