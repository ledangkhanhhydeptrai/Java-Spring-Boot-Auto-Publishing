package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/**
 * Durable single-task transport. Manual confirmation or persisted Sheet authorization; no account reassignment.
 */
@Service
public class UnipileManualPublishService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final UnipileAccountService accounts;
    private final GroupDispatchClaimStore claims;
    private final GroupProductionExecutionStore execution;
    private final String key;
    private final boolean enabled;

    public UnipileManualPublishService(JdbcTemplate db, PlatformTransactionManager manager, UnipileAccountService accounts,
                                       @Value("${UNIPILE_API_KEY:}") String key,
                                       @Value("${app.group.unipile-manual.enabled:false}") boolean manual,
                                       @Value("${app.group.unipile-pilot.enabled:false}") boolean oldPilot,
                                       @Value("${app.group.legacy-pilot.enabled:false}") boolean legacy) {
        this.db = db;
        this.accounts = accounts;
        this.key = key;
        this.enabled = manual && !oldPilot && !legacy && !key.isBlank();
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        claims = new GroupDispatchClaimStore(db);
        execution = new GroupProductionExecutionStore(db, manager);
    }

    public record Config(boolean enabled) {
    }

    public record Recent(UUID taskId, String text, String status, String permalink) {
    }

    public record Result(UUID taskId, String status, String permalink, String resultCode) {
    }

    private record Reserved(GroupDispatchEnvelope event, UUID token, GroupProductionPublisher.Request request) {
    }

    public Config config(UUID w) {
        accounts.scope(w);
        return new Config(enabled);
    }

    public List<Recent> recent(UUID w, UUID g) {
        accounts.scope(w);
        return db.query("""
                SELECT t.id,p.content,t.status,t.published_url FROM group_dispatch_outbox o
                JOIN group_publishing_tasks t ON t.id=o.task_id JOIN facebook_groups g ON g.id=t.facebook_group_id
                JOIN posts p ON p.id=t.post_id AND p.workspace_id=g.workspace_id
                WHERE o.state='DIRECT_RESERVED' AND g.workspace_id=? AND g.id=?
                ORDER BY o.created_at DESC,o.event_id LIMIT 20
                """, (r, n) -> new Recent(r.getObject(1, UUID.class), r.getString(2), r.getString(3), r.getString(4)), w, g);
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }

    private UnipilePilotPayload.Candidate candidate(UUID w, UUID g, UUID t) {
        var rows = UnipilePilotPayload.load(db, w, g, t);
        if (rows.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Task outside workspace/group");
        return rows.getFirst();
    }

    static boolean validReady(UnipilePilotPayload.Candidate c, String hash) {
        return c != null && "READY".equals(c.status()) && c.due() && (c.eligibleText() || c.eligibleMedia()) && c.sha256().equals(hash);
    }

    public Result publish(UUID w, UUID g, UUID t, String snapshot, boolean confirmed) {
        return publishBound(w, g, t, snapshot, confirmed, null);
    }

    // Sheet execution binds the same account that was approved in the preview.
    public Result publishBound(UUID w, UUID g, UUID t, String snapshot, boolean confirmed, String expectedAccount) {
        return publishAuthorized(w,g,t,snapshot,confirmed,expectedAccount,null,null);
    }

    /** Only the Sheet runner may supply this stored, admin-authorized scope. */
    record AutoPermit(UUID connection,UUID generation) {}
    Result publishAutoBound(UUID w,UUID g,UUID t,String snapshot,String account,AutoPermit permit) {
        if(permit==null)throw conflict("Missing persisted automation authorization");
        return publishAuthorized(w,g,t,snapshot,true,account,permit,null);
    }
    public Result publishCompanyBound(UUID w,UUID g,UUID t,String snapshot,String account,
            com.socialhub.googlesheets.company.CompanySheetDispatchGuard company) {
        if(company==null || !company.groupEnabled()) throw conflict("Company Group dispatch disabled");
        company.verifyGroupTask(t);
        return publishAuthorized(w,g,t,snapshot,true,account,null,company);
    }
    private Result publishAuthorized(UUID w, UUID g, UUID t, String snapshot, boolean confirmed, String expectedAccount,AutoPermit permit,
            com.socialhub.googlesheets.company.CompanySheetDispatchGuard company) {
        if (!enabled)
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Manual publish disabled; disable both old pilots first");
        accounts.scope(w);
        if (!confirmed || g == null || t == null || snapshot == null || !snapshot.matches("[a-f0-9]{64}"))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Confirm one approved task and its current snapshot");
        if(company==null && Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM company_sheet_group_tasks WHERE task_id=?)",Boolean.class,t)))
            throw conflict("Use company Group dispatcher");
        var c = candidate(w, g, t);
        var binding = accounts.binding(w, t);
        if (binding == null || !snapshot.equals(binding.hash()) || !validReady(c, snapshot))
            throw conflict("Task or saved approval changed; refresh before publishing");
        String account = binding.accountId();
        if (expectedAccount != null && !expectedAccount.equals(account))
            throw conflict("Approved account changed; refresh before publishing");
        // This pilot is only for groups administered by the selected, authorized account.
        var group = accounts.checkGroup(w, g, account);
        if (!group.eligible() || !group.admin())
            throw conflict("Selected account must be an eligible administrator of the test group");
        var publisher = new UnipilePilotPublisher(db, new UnipilePilotClient(key, account, (status, retryAfter) -> accounts.pauseOnProviderStatus(w, account, status, retryAfter)),
                w, g, t, c.externalGroupId(), snapshot, c.hasMedia(), () -> {
            var b = accounts.binding(w, t);
            if (b == null || !account.equals(b.accountId()) || !snapshot.equals(b.hash())) return false;
            if(company!=null) company.verifyGroupTask(t);
            var live = accounts.checkGroup(w, g, account);
            return live.eligible() && live.admin();
        });
        // Durable one-time reservation: claim, outbox and inbox commit together before any external POST.
        Reserved r = Objects.requireNonNull(tx.execute(s -> {
            if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(74240001::bigint)", Boolean.class)))
                throw conflict("Another manual request is preparing; refresh status");
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM group_publishing_tasks WHERE status='PROCESSING')", Boolean.class)))
                throw conflict("Another Group task is processing; reconcile it first");
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM group_unipile_accounts WHERE workspace_id=? AND paused=true AND pause_reason IN ('HTTP_401','HTTP_403','HTTP_429'))", Boolean.class, w)))
                throw conflict("Workspace has a provider restriction; resolve it before further pilot publishing");
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM group_dispatch_outbox WHERE state='DIRECT_RESERVED' AND created_at>now()-interval '60 seconds')", Boolean.class)))
                throw conflict("Manual pilot cooldown; wait at least 60 seconds between requests");
            if(company==null && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM company_sheet_group_tasks m JOIN group_publishing_tasks t ON t.id=m.task_id
                  JOIN group_dispatch_inbox i ON i.task_id=t.id JOIN facebook_groups g ON g.id=t.facebook_group_id
                  LEFT JOIN group_unipile_task_accounts a ON a.task_id=t.id
                  WHERE (g.external_group_id=(SELECT external_group_id FROM facebook_groups WHERE id=?) OR a.account_id=?)
                    AND i.started_at>now()-interval '5 minutes')
                """,Boolean.class,g,account)))throw conflict("Company Group cooldown");
            if(permit!=null) {
                // Serialize pause and the one-time send reservation; never claim a task outside the persisted batch.
                var permits=db.query("""
                    SELECT r.generation FROM group_sheet_auto_runs r
                    JOIN workspace_members m ON m.workspace_id=r.workspace_id AND m.user_id=r.actor_id
                    JOIN group_sheet_auto_items i ON i.connection_id=r.connection_id
                    JOIN group_publishing_tasks t ON t.id=i.task_id AND t.facebook_group_id=r.facebook_group_id
                    JOIN posts p ON p.id=t.post_id AND p.workspace_id=r.workspace_id
                    JOIN group_sheet_writeback_targets wb ON wb.connection_id=r.connection_id AND wb.workspace_id=r.workspace_id AND wb.facebook_group_id=r.facebook_group_id AND wb.enabled=TRUE
                    WHERE r.connection_id=? AND r.generation=? AND r.workspace_id=? AND r.facebook_group_id=?
                      AND r.state='RUNNING' AND r.account_id=? AND i.task_id=? AND i.payload_hash=?
                      AND t.scheduled_at=i.scheduled_at AND m.role IN ('OWNER','ADMIN')
                      AND EXISTS(SELECT 1 FROM google_sheet_import_links l JOIN excel_imports e ON e.id=l.import_id AND e.workspace_id=l.workspace_id
                        JOIN excel_import_rows er ON er.import_id=e.id AND er.post_id=p.id
                        WHERE l.connection_id=r.connection_id AND l.workspace_id=r.workspace_id AND l.enabled=TRUE)
                    FOR UPDATE OF r
                    """,(rs,n)->rs.getObject(1,UUID.class),permit.connection(),permit.generation(),w,g,account,t,snapshot);
                if(permits.size()!=1)throw conflict("Automation authorization, schedule or source changed before dispatch");
                if(Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM group_publishing_tasks t LEFT JOIN group_unipile_task_accounts a ON a.task_id=t.id
                      WHERE (t.facebook_group_id=? OR (a.workspace_id=? AND a.account_id=?))
                            AND ((t.status='PUBLISHED' AND t.published_at>now()-interval '5 minutes')
                              OR (t.status='NEEDS_REVIEW' AND EXISTS(SELECT 1 FROM group_dispatch_inbox i WHERE i.task_id=t.id AND COALESCE(i.completed_at,i.started_at)>now()-interval '5 minutes'))))
                    """,Boolean.class,g,w,account)))throw conflict("Automation spacing changed; reconcile before continuing");
                Long today=db.queryForObject("""
                    SELECT COUNT(*) FROM group_publishing_tasks WHERE facebook_group_id=? AND ((status='PUBLISHED' AND (published_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) OR (status='NEEDS_REVIEW' AND EXISTS(SELECT 1 FROM group_dispatch_inbox i WHERE i.task_id=group_publishing_tasks.id AND (COALESCE(i.completed_at,i.started_at) AT TIME ZONE 'Asia/Ho_Chi_Minh')::date=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date)))
                    """,Long.class,g);
                if(today==null||today>=10)throw conflict("Automation daily limit reached; reconcile before continuing");
            }
            if(company!=null){
                company.lockGroupTask(t);
                // Preserve the existing provider restriction and conservative Group daily ceiling.
                if(Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM group_dispatch_inbox i JOIN group_publishing_tasks t ON t.id=i.task_id
                        LEFT JOIN group_unipile_task_accounts a ON a.task_id=t.id
                        JOIN facebook_groups g ON g.id=t.facebook_group_id
                        WHERE (g.external_group_id=(SELECT external_group_id FROM facebook_groups WHERE id=?) OR a.account_id=?)
                          AND i.started_at>now()-interval '5 minutes')
                    """,Boolean.class,g,account)))throw conflict("Company Group cooldown");
                Long used=db.queryForObject("""
                    SELECT count(*) FROM group_publishing_tasks t JOIN facebook_groups g ON g.id=t.facebook_group_id
                    LEFT JOIN group_dispatch_inbox i ON i.task_id=t.id
                    WHERE g.external_group_id=(SELECT external_group_id FROM facebook_groups WHERE id=?)
                       AND (coalesce(i.started_at,t.published_at) AT TIME ZONE 'Asia/Ho_Chi_Minh')::date=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
                    """,Long.class,g);
                if(used==null||used>=10)throw conflict("Company Group daily limit reached");
                db.queryForObject("SELECT set_config('app.company_sheet_group_claim',?,true)",String.class,t.toString());
            }
            var current = candidate(w, g, t);
            var b = accounts.binding(w, t);
            if (!validReady(current, snapshot) || b == null || !account.equals(b.accountId()) || !snapshot.equals(b.hash()) || !c.externalGroupId().equals(current.externalGroupId()))
                throw conflict("Task changed; refresh before publishing");
            var staged = claims.claimAndStage(w, g, 1, t);
            if (staged.size() != 1) throw conflict("Task already dispatched or not READY");
            UUID eventId = staged.getFirst().eventId(), token = UUID.randomUUID();
            if (db.update("UPDATE group_dispatch_outbox SET state='DIRECT_RESERVED' WHERE event_id=? AND state='PENDING'", eventId) != 1)
                throw new IllegalStateException("Direct reservation failed");
            db.update("""
                    INSERT INTO group_dispatch_inbox(event_id,task_id,state,execution_token,review_after)
                    VALUES (?,?,'STARTED',?,now()+interval '30 minutes')
                    """, eventId, t, token);
            var event = new GroupDispatchEnvelope(eventId, t, w, g);
            return new Reserved(event, token, new GroupProductionPublisher.Request(event, current.postId(), current.externalGroupId()));
        }));
        String state = "NEEDS_REVIEW", code = "PROVIDER_OUTCOME_UNKNOWN", link = null, remoteId = null;
        try {
            if (!publisher.isAuthorized(r.request())) code = "PROVIDER_NOT_AUTHORIZED";
            else {
                var result = publisher.publish(r.request());
                if (result != null && result.outcome() == GroupProductionPublisher.Outcome.PUBLISHED && GroupPublicationLink.matches(r.request().externalGroupId(), result.permalink())) {
                    state = "PUBLISHED";
                    code = "PROVIDER_CONFIRMED";
                    link = result.permalink();
                    remoteId = result.remotePostId();
                } else if (result != null && result.outcome() == GroupProductionPublisher.Outcome.FAILED) {
                    state = "FAILED";
                    code = "PROVIDER_DEFINITIVE_FAILURE";
                }
            }
        } catch (RuntimeException uncertain) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Group task {}: execution exception {}; outcome unconfirmed", t, uncertain.getClass().getSimpleName());
        }
        if (!execution.finish(r.event(), r.token(), state, link, code, remoteId))
            return new Result(t, "NEEDS_REVIEW", null, "EXECUTION_UNCERTAIN");
        return new Result(t, state, link, code);
    }

    /**
     * Review only. Never retry or publish from a timer.
     */
    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void review() {
        try (var maintenanceLease = com.socialhub.maintenance.MaintenanceGate.tryEnter()) {
            if (maintenanceLease == null) return;
            if (!enabled) return;
            var expired = db.query("""
                    SELECT g.workspace_id,g.id,t.id FROM group_dispatch_outbox o JOIN group_dispatch_inbox i ON i.event_id=o.event_id
                    JOIN group_publishing_tasks t ON t.id=o.task_id JOIN facebook_groups g ON g.id=t.facebook_group_id
                    WHERE o.state='DIRECT_RESERVED' AND i.state='STARTED' AND i.review_after<=now() AND t.status='PROCESSING'
                    ORDER BY i.review_after LIMIT 20
                    """, (r, n) -> new UUID[]{r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getObject(3, UUID.class)});
            for (var e : expired) execution.reviewExpired(e[0], e[1], 1, e[2]);
        }
    }
}
