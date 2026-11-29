package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

@Service
public class UnipileAccountService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String workspace, key;
    private final Set<String> allowed;

    public UnipileAccountService(JdbcTemplate db, PlatformTransactionManager manager,
                                 @Value("${app.group.unipile-accounts.workspace-id:}") String workspace,
                                 @Value("${app.group.unipile-accounts.allowed-ids:}") String ids,
                                 @Value("${UNIPILE_API_KEY:}") String key) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.workspace = workspace;
        this.key = key;
        Set<String> a = new HashSet<>();
        for (String id : ids.split(","))
            if (!id.isBlank()) {
                if (!UnipileAccountDirectory.validId(id.trim()))
                    throw new IllegalArgumentException("Invalid Unipile allowlist");
                a.add(id.trim());
            }
        this.allowed = Set.copyOf(a);
    }

    public record AccountView(String id, String name, String status, boolean locked, boolean paused, String pauseReason,
                              String checkedAt, String resumeAfter) {
    }

    public record TaskView(UUID taskId, UUID postId, String status, boolean due, String text, String mediaType,
                           String sha256, String accountId, boolean eligible, int mediaCount, String diagnosis) {
    }

    public record GroupView(String membershipStatus, boolean admin, boolean eligible) {
    }

    record Binding(String accountId, String hash) {
    }

    void scope(UUID w) {
        if (!w.toString().equalsIgnoreCase(workspace) || allowed.isEmpty() || key.isBlank())
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Unipile workspace/allowlist/API key not configured");
    }

    private void accountScope(UUID w, String id) {
        scope(w);
        if (!UnipileAccountDirectory.validId(id) || !allowed.contains(id))
            throw new ApiException(HttpStatus.FORBIDDEN, "Account outside authorized workspace scope");
    }

    private UnipileAccountDirectory directory() {
        return new UnipileAccountDirectory(key);
    }

    private ApiException providerFailure(UnipileAccountDirectory.ProviderError e) {
        return new ApiException(e.status == 404 ? HttpStatus.NOT_FOUND : HttpStatus.BAD_GATEWAY, "Unipile request unavailable (HTTP " + e.status + ")");
    }

    public List<AccountView> list(UUID w) {
        scope(w);
        return db.query("SELECT account_id,display_name,provider_status,provider_locked,paused,pause_reason,checked_at,resume_after FROM group_unipile_accounts WHERE workspace_id=? ORDER BY display_name,account_id",
                (r, n) -> new AccountView(r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4), r.getBoolean(5), r.getString(6), r.getString(7), r.getString(8)), w).stream().filter(a -> allowed.contains(a.id())).toList();
    }

    public List<AccountView> sync(UUID w) {
        scope(w);
        final List<UnipileAccountDirectory.Account> found;
        try {
            found = directory().accounts(allowed);
        } catch (UnipileAccountDirectory.ProviderError e) {
            throw providerFailure(e);
        }
        tx.executeWithoutResult(s -> {
            // Missing from this response is not proof of deletion (pagination may exist). Fail closed.
            db.update("UPDATE group_unipile_accounts SET provider_status='not_observed',provider_locked=true,checked_at=now() WHERE workspace_id=?", w);
            for (var a : found)
                db.update("""
                        INSERT INTO group_unipile_accounts(workspace_id,account_id,display_name,provider_status,provider_locked,checked_at)
                        VALUES (?,?,?,?,?,now()) ON CONFLICT(workspace_id,account_id) DO UPDATE SET display_name=excluded.display_name,
                        provider_status=excluded.provider_status,provider_locked=excluded.provider_locked,checked_at=now()
                        """, w, a.id(), a.name(), a.status(), a.locked());
        });
        return list(w);
    }

    private String externalGroup(UUID w, UUID g) {
        var rows = db.query("SELECT external_group_id FROM facebook_groups WHERE workspace_id=? AND id=?", (r, n) -> r.getString(1), w, g);
        if (rows.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Group outside workspace");
        return rows.getFirst();
    }

    public GroupView checkGroup(UUID w, UUID g, String id) {
        accountScope(w, id);
        String external = externalGroup(w, g);
        if (paused(w, id)) return new GroupView("paused", false, false);
        try {
            var a = directory().accounts(allowed).stream().filter(x -> id.equals(x.id())).findFirst();
            if (a.isEmpty()) {
                db.update("UPDATE group_unipile_accounts SET provider_status='not_observed',provider_locked=true,checked_at=now() WHERE workspace_id=? AND account_id=?", w, id);
                return new GroupView("unavailable", false, false);
            }
            var current = a.get();
            db.update("UPDATE group_unipile_accounts SET display_name=?,provider_status=?,provider_locked=?,checked_at=now() WHERE workspace_id=? AND account_id=?", current.name(), current.status(), current.locked(), w, id);
            if (!current.operational() || paused(w, id)) return new GroupView("unavailable", false, false);
            var group = directory().group(id, external);
            return new GroupView(group.membershipStatus(), group.admin(), group.member() && !paused(w, id));
        } catch (UnipileAccountDirectory.ProviderError e) {
            pauseOnProviderStatus(w, id, e.status, e.retryAfter);
            throw providerFailure(e);
        }
    }

    private boolean paused(UUID w, String id) {
        var rows = db.query("SELECT paused FROM group_unipile_accounts WHERE workspace_id=? AND account_id=?", (r, n) -> r.getBoolean(1), w, id);
        return rows.size() != 1 || rows.getFirst();
    }

    public void setPaused(UUID w, String id, boolean value) {
        accountScope(w, id);
        // Resume requires a fresh live status and never clears an account restriction at the provider.
        if (!value) {
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM group_unipile_accounts WHERE workspace_id=? AND account_id=? AND resume_after>now())", Boolean.class, w, id)))
                throw new ApiException(HttpStatus.CONFLICT, "Provider cooldown is still active");
            try {
                if (directory().accounts(allowed).stream().noneMatch(a -> id.equals(a.id()) && a.operational()))
                    throw new ApiException(HttpStatus.CONFLICT, "Account not operational");
            } catch (UnipileAccountDirectory.ProviderError e) {
                throw providerFailure(e);
            }
        }
        if (db.update("UPDATE group_unipile_accounts SET paused=?,pause_reason=CASE WHEN ? THEN COALESCE(pause_reason,'OPERATOR_PAUSED') ELSE NULL END,resume_after=CASE WHEN ? THEN resume_after ELSE NULL END WHERE workspace_id=? AND account_id=? AND (? OR resume_after IS NULL OR resume_after<=now())", value, value, value, w, id, value) != 1)
            throw new ApiException(HttpStatus.NOT_FOUND, "Sync account first");
    }

    static java.time.Instant cooldown(String retryAfter, java.time.Instant now) {
        // Conservative minimum on 429, even if Retry-After is absent/invalid.
        var minimum = now.plusSeconds(3600);
        if (retryAfter == null || retryAfter.isBlank()) return minimum;
        try {
            var target = now.plusSeconds(Long.parseLong(retryAfter.trim()));
            return target.isAfter(minimum) ? target : minimum;
        } catch (RuntimeException ignored) {
            try {
                var target = java.time.ZonedDateTime.parse(retryAfter, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return target.isAfter(minimum) ? target : minimum;
            } catch (RuntimeException invalid) {
                return minimum;
            }
        }
    }

    void pauseOnProviderStatus(UUID w, String id, int status, String retryAfter) {
        if (status == 401 || status == 403 || status == 429) {
            java.sql.Timestamp until = status == 429 ? java.sql.Timestamp.from(cooldown(retryAfter, java.time.Instant.now())) : null;
            db.update("UPDATE group_unipile_accounts SET paused=true,pause_reason=?,resume_after=GREATEST(resume_after,CAST(? AS timestamptz)) WHERE workspace_id=? AND account_id=?", "HTTP_" + status, until, w, id);
        }
    }

    public List<TaskView> tasks(UUID w, UUID g) {
        scope(w);
        externalGroup(w, g);
        var ids = db.query("""
                SELECT t.id FROM group_publishing_tasks t JOIN posts p ON p.id=t.post_id AND p.workspace_id=?
                WHERE t.facebook_group_id=? AND t.status IN ('READY','PENDING') AND NOT EXISTS(SELECT 1 FROM group_dispatch_outbox o WHERE o.task_id=t.id)
                ORDER BY CASE WHEN t.status='READY' THEN 0 ELSE 1 END,t.scheduled_at NULLS LAST,t.id LIMIT 20
                """, (r, n) -> r.getObject(1, UUID.class), w, g);
        List<TaskView> result = new ArrayList<>();
        for (UUID id : ids) {
            var cs = UnipilePilotPayload.load(db, w, g, id);
            if (cs.size() != 1) continue;
            var c = cs.getFirst();
            var b = binding(w, id);
            result.add(new TaskView(id, c.postId(), c.status(), c.due(), c.text(), c.mediaType(), c.sha256(), b == null ? null : b.accountId(), c.eligibleText() || c.eligibleMedia(), c.mediaCount(), c.diagnosis()));
        }
        return result;
    }

    Binding binding(UUID w, UUID task) {
        var rows = db.query("SELECT account_id,approved_sha256 FROM group_unipile_task_accounts WHERE workspace_id=? AND task_id=?", (r, n) -> new Binding(r.getString(1), r.getString(2)), w, task);
        return rows.size() == 1 ? rows.getFirst() : null;
    }

    public void bind(UUID w, UUID g, UUID task, String id, String hash) {
        accountScope(w, id);
        if (g == null || task == null) throw new ApiException(HttpStatus.BAD_REQUEST, "Group and task required");
        if (hash == null || !hash.matches("[a-f0-9]{64}"))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid approved snapshot");
        if (!checkGroup(w, g, id).eligible()) throw new ApiException(HttpStatus.CONFLICT, "Account/group not eligible");
        tx.executeWithoutResult(s -> {
            var locked = db.query("SELECT t.id FROM group_publishing_tasks t JOIN facebook_groups g ON g.id=t.facebook_group_id WHERE t.id=? AND g.id=? AND g.workspace_id=? FOR UPDATE OF t", (r, n) -> r.getObject(1, UUID.class), task, g, w);
            if (locked.size() != 1) throw new ApiException(HttpStatus.NOT_FOUND, "Task outside workspace/group");
            var c = UnipilePilotPayload.load(db, w, g, task).getFirst();
            if (!"READY".equals(c.status()) || !(c.eligibleText() || c.eligibleMedia()) || !hash.equals(c.sha256()) || paused(w, id)
                    || Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM group_dispatch_outbox WHERE task_id=?)", Boolean.class, task)))
                throw new ApiException(HttpStatus.CONFLICT, "Task changed, not READY, or already dispatched");
            var old = binding(w, task);
            if (old != null && (!old.accountId().equals(id) || !old.hash().equals(hash)))
                throw new ApiException(HttpStatus.CONFLICT, "Task already bound; no automatic reassignment");
            db.update("INSERT INTO group_unipile_task_accounts(task_id,workspace_id,account_id,approved_sha256) VALUES (?,?,?,?) ON CONFLICT(task_id) DO NOTHING", task, w, id, hash);
        });
    }

    boolean authorized(UUID w, UUID g, UUID task, String id, String hash) {
        try {
            var b = binding(w, task);
            return b != null && id.equals(b.accountId()) && hash.equals(b.hash()) && checkGroup(w, g, id).eligible();
        } catch (RuntimeException failure) {
            return false;
        }
    }
}
