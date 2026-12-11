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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    private final TransactionTemplate immediateTx;
    private final boolean legacyWorkers;

    public ConfirmedLinkSyncService(JdbcTemplate db, GoogleSheetsWritebackService links,
                                    GroupWritebackTargetService groups, PlatformTransactionManager manager,
                                    @Value("${app.google-sheets.writeback-worker-enabled:false}") boolean oldHi,
                                    @Value("${app.group.writeback.enabled:false}") boolean oldL) {
        this.db = db;
        this.links = links;
        this.groups = groups;
        this.tx = new TransactionTemplate(manager);
        this.immediateTx = new TransactionTemplate(manager);
        this.immediateTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.legacyWorkers = oldHi || oldL;
    }

    public record Status(UUID connectionId, boolean enabled, boolean canStart,
                         String lastState, OffsetDateTime lastRunAt,
                         int hiWritten, int lWritten, int conflicts) {
    }

    private record Run(UUID id, UUID workspace, long revision, int cursor) {
    }

    private record ImmediateTarget(Run run, UUID importId, int sheetRow,
                                   String externalId, String publishedUrl) { }

    /**
     * Shared post-commit hook for any confirmed LIVE Facebook Page publication.
     * Invoke inside the transaction which persists PUBLISHED, external_post_id,
     * published_url and published_at. The caller must have verified the actual
     * publication; an accepted VIDEO upload or REEL FINISH is not enough.
     * This method never throws back into the publisher and never sends to Meta.
     */
    public void syncPublishedFanpageJobAfterCommit(UUID jobId) {
        if (legacyWorkers || jobId == null) return;
        try {
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs WHERE job_id=?)",Boolean.class,jobId)))return;
            if (!TransactionSynchronizationManager.isActualTransactionActive()
                    || !TransactionSynchronizationManager.isSynchronizationActive()) {
                log.warn("[FANPAGE WRITEBACK] No active commit hook for job={}; periodic sync retained", jobId);
                return;
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        syncPublishedFanpageJob(jobId);
                    } catch (RuntimeException failure) {
                        log.warn("[FANPAGE WRITEBACK] Post-commit sync deferred job={} cause={}",
                                jobId, failure.getClass().getSimpleName());
                    }
                }
            });
        } catch (RuntimeException failure) {
            log.warn("[FANPAGE WRITEBACK] Cannot register commit hook job={} cause={}",
                    jobId, failure.getClass().getSimpleName());
        }
    }

    /**
     * Called after a real Fanpage publication has committed. Resolve the exact
     * destination dynamically. Use the same per-connection lock and permission
     * checks as the periodic writer; never call a publisher or change a Job.
     * The existing poll is the durable fallback if this attempt cannot run.
     */
    public void syncPublishedFanpageJob(UUID jobId) {
        if (legacyWorkers || jobId == null) return;
        try {
            immediateTx.executeWithoutResult(status -> {
                var multipart=db.query("""
                    SELECT c.connection_id,c.workspace_id,c.revision,c.cursor_row FROM fanpage_media_parts t
                    JOIN fanpage_media_preparations f ON f.id=t.preparation_id
                    JOIN confirmed_link_sync c ON c.connection_id=f.connection_id AND c.workspace_id=f.workspace_id
                    WHERE t.publishing_job_id=? AND c.enabled FOR UPDATE OF c SKIP LOCKED
                    """,(rs,n)->new Run(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getLong(3),rs.getInt(4)),jobId);
                if(!multipart.isEmpty()) {
                    for(var run:multipart)if(allowed(run.workspace(),run.id()))links.syncMultiMediaReceipts(run.workspace(),run.id(),jobId);
                    return;
                }
                var targets = db.query("""
                        SELECT c.connection_id,c.workspace_id,c.revision,c.cursor_row,
                               m.import_id,m.sheet_row_number,j.external_post_id,j.published_url
                        FROM confirmed_link_sync c
                        JOIN google_sheet_resolved_rows m ON m.connection_id=c.connection_id
                          AND m.workspace_id=c.workspace_id
                        JOIN excel_imports e ON e.id=m.import_id AND e.workspace_id=c.workspace_id
                        JOIN publishing_jobs j ON j.post_id=m.post_id AND j.social_account_id=e.social_account_id
                        JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=c.workspace_id
                        WHERE j.id=? AND j.status='PUBLISHED' AND j.published_at IS NOT NULL
                          AND a.platform='FACEBOOK_PAGE' AND c.enabled
                          AND NULLIF(BTRIM(j.external_post_id),'') IS NOT NULL
                          AND NULLIF(BTRIM(j.published_url),'') IS NOT NULL
                        ORDER BY c.connection_id,m.sheet_row_number
                        FOR UPDATE OF c SKIP LOCKED
                        """, (r,n) -> new ImmediateTarget(
                        new Run(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getLong(3), r.getInt(4)),
                        r.getObject(5, UUID.class), r.getInt(6), r.getString(7), r.getString(8)), jobId);
                // A job can have multiple explicit Sheet links. Repeated targets for one
                // connection would violate the unique-row mapping; fail before any writes.
                if (targets.stream().map(t -> t.run().id()).distinct().count() != targets.size()) {
                    log.warn("[FANPAGE WRITEBACK] Ambiguous target job={}; periodic review retained", jobId);
                    return;
                }
                for (var target : targets) {
                    var run = target.run();
                    if (!allowed(run.workspace(), run.id())) {
                        finish(run, false, "PERMISSION_CHANGED", run.cursor(), 0, 0, 0);
                        continue;
                    }
                    var result = links.syncConfirmedFanpageRow(run.workspace(), run.id(), target.importId(),
                            target.sheetRow(), target.externalId(), target.publishedUrl());
                    if (result.conflicts() > 0 || !result.errors().isEmpty()) {
                        finish(run, false, "REVIEW_REQUIRED", run.cursor(), result.written(), 0, result.conflicts());
                    }
                    // On success do not move the periodic cursor or last_run_at:
                    // older pending links must keep their original poll eligibility.
                    log.info("[FANPAGE WRITEBACK] Immediate job={} sheet={} row={} written={} unchanged={} conflicts={}",
                            jobId, run.id(), target.sheetRow(), result.written(), result.unchanged(), result.conflicts());
                }
            });
        } catch (RuntimeException failure) {
            // Preserve the existing enabled state for the next periodic reconciliation.
            // The periodic service still applies its original error/review policy.
            log.warn("[FANPAGE WRITEBACK] Immediate sync deferred job={} cause={}",
                    jobId, failure.getClass().getSimpleName());
        }
    }

    /** Called only after the scoped Threads publisher committed its confirmed permalink. */
    public void syncPublishedThreadsJob(UUID jobId) {
        if (legacyWorkers || jobId==null) return;
        try {
            immediateTx.executeWithoutResult(status -> {
                var targets=db.query("""
                        SELECT c.connection_id,c.workspace_id,c.revision,c.cursor_row,
                               m.import_id,m.source_row,j.external_post_id,j.published_url
                        FROM threads_sheet_auto_jobs m JOIN threads_sheet_auto_runs r ON r.id=m.run_id
                        JOIN publishing_jobs j ON j.id=m.job_id AND j.social_account_id=r.account_id
                        JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=r.workspace_id
                        JOIN confirmed_link_sync c ON c.connection_id=r.connection_id AND c.workspace_id=r.workspace_id
                        WHERE j.id=? AND j.status='PUBLISHED' AND j.published_at IS NOT NULL AND a.platform='THREADS'
                          AND c.enabled AND NULLIF(BTRIM(j.external_post_id),'') IS NOT NULL
                          AND NULLIF(BTRIM(j.published_url),'') IS NOT NULL
                        FOR UPDATE OF c SKIP LOCKED
                        """,(rs,n)->new ImmediateTarget(new Run(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getLong(3),rs.getInt(4)),rs.getObject(5,UUID.class),rs.getInt(6),rs.getString(7),rs.getString(8)),jobId);
                if (targets.size()!=1) return; // existing periodic reconciliation remains the fallback
                var target=targets.getFirst();
                var run=target.run();
                if (!allowed(run.workspace(),run.id())) return;
                var result=links.syncConfirmedThreadsRow(run.workspace(),run.id(),target.importId(),target.sheetRow(),target.externalId(),target.publishedUrl());
                if (result.conflicts()>0 || !result.errors().isEmpty()) {
                    // Leave shared H/I/L scheduler's review policy intact; no retry of Meta publishing.
                    log.warn("[THREADS WRITEBACK] Immediate row requires review job={} row={} conflicts={}",jobId,target.sheetRow(),result.conflicts());
                } else {
                    log.info("[THREADS WRITEBACK] Immediate job={} row={} written={} unchanged={}",jobId,target.sheetRow(),result.written(),result.unchanged());
                }
            });
        } catch (RuntimeException failure) {
            log.warn("[THREADS WRITEBACK] Immediate sync deferred job={} cause={}",jobId,failure.getClass().getSimpleName());
        }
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

    @Scheduled(initialDelay=15000,fixedDelay=30000)
    public void tickMultiMediaReceipts() {
        try(var lease=com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if(lease==null||legacyWorkers)return;
            try {
                tx.executeWithoutResult(s->{
                    var rows=db.query("""
                        SELECT c.connection_id,c.workspace_id,c.revision,c.cursor_row FROM confirmed_link_sync c
                        WHERE c.enabled AND EXISTS(SELECT 1 FROM fanpage_media_preparations f WHERE f.connection_id=c.connection_id AND f.workspace_id=c.workspace_id
                         AND f.receipt_written_at IS NULL AND f.receipt_error IS NULL
                         AND (SELECT count(*) FROM fanpage_media_parts t JOIN publishing_jobs j ON j.id=t.publishing_job_id WHERE t.preparation_id=f.id AND j.status='PUBLISHED' AND j.published_at IS NOT NULL)=f.part_count)
                        ORDER BY c.connection_id LIMIT 1 FOR UPDATE OF c SKIP LOCKED
                        """,(rs,n)->new Run(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getLong(3),rs.getInt(4)));
                    if(!rows.isEmpty()){var run=rows.getFirst();if(allowed(run.workspace(),run.id()))links.syncMultiMediaReceipts(run.workspace(),run.id(),null);}
                });
            }catch(RuntimeException ex){log.warn("[FANPAGE MULTI WRITEBACK] Deferred: {}",ex.getClass().getSimpleName());}
        }
    }

    @Scheduled(initialDelay = 10000, fixedDelay = 30000)
    public void tick() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if (legacyWorkers) return;
            // Fanpage pilot tabs stay eligible for faster writeback even after the run ends.
            // Other tabs keep their two-minute eligibility window. Shared H/I/L sync stays intact.
            // An explicit DB opt-in is required even on restart. Serialize the selected Sheet across API instances.
            Run[] selected = new Run[1];
            try {
                tx.executeWithoutResult(s -> {
                    var rows = db.query("""
                            SELECT c.connection_id,c.workspace_id,c.revision,c.cursor_row FROM confirmed_link_sync c
                            WHERE c.enabled AND (c.last_run_at IS NULL OR c.last_run_at <= NOW() -
                                CASE WHEN EXISTS (
                                    SELECT 1 FROM fanpage_pilot_control f
                                    WHERE f.connection_id=c.connection_id AND f.workspace_id=c.workspace_id
                                ) THEN INTERVAL '30 seconds' ELSE INTERVAL '2 minutes' END)
                            ORDER BY c.last_run_at NULLS FIRST, c.connection_id LIMIT 1 FOR UPDATE OF c SKIP LOCKED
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
                log.warn("Confirmed link sync stopped: {} | reason={}", failure.getClass().getSimpleName(), failure.getMessage());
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
    }

    private void finish(Run run, boolean enable, String state, int cursor, int hi, int l, int conflicts) {
        db.update("""
                UPDATE confirmed_link_sync SET enabled=?,last_state=?,cursor_row=?,last_hi_written=?,last_l_written=?,last_conflicts=?,
                  last_run_at=NOW(),updated_at=NOW(),revision=revision+1
                WHERE connection_id=? AND workspace_id=? AND revision=?
                """, enable, state, cursor, hi, l, conflicts, run.id(), run.workspace(), run.revision());
    }
}
