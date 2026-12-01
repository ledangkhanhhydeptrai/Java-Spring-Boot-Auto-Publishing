package com.socialhub.grouppublishingtask.dispatch;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;

/**
 * Offline guard tests: no DB connections, no real account/API key, no provider requests.
 */
public class UnipilePhase24ContractTest {
    static int count;

    static void check(boolean pass) {
        if (!pass) throw new AssertionError("check " + (count + 1));
        count++;
    }

    static void reject(HttpStatus expected, Runnable action) {
        try {
            action.run();
        } catch (ApiException e) {
            check(e.status == expected);
            return;
        }
        throw new AssertionError("Expected rejection: " + expected);
    }

    static UnipilePilotPayload.Candidate c(String state, boolean due, boolean approved, String text, List<UnipilePilotPayload.MediaRef> media) {
        return new UnipilePilotPayload.Candidate(UUID.randomUUID(), "123", text, state, due, approved, media, UnipilePilotPayload.snapshot(text, media));
    }

    public static void main(String[] args) {
        var a = new UnipilePilotPayload.MediaRef("IMAGE", "https://res.cloudinary.com/test/image/upload/v1/a.jpg");
        var b = new UnipilePilotPayload.MediaRef("IMAGE", "https://res.cloudinary.com/test/image/upload/v1/b.png");
        var ready = c("READY", true, true, "demo", List.of(a, b));
        check(UnipileManualPublishService.validReady(ready, ready.sha256()));
        check(!UnipileManualPublishService.validReady(ready, "wrong"));
        check(!UnipileManualPublishService.validReady(null, ready.sha256()));
        for (String state : List.of("PENDING", "PROCESSING", "PUBLISHED", "FAILED", "NEEDS_REVIEW")) {
            var x = c(state, true, true, "demo", List.of(a, b));
            check(!UnipileManualPublishService.validReady(x, x.sha256()));
        }
        var future = c("READY", false, true, "demo", List.of(a, b));
        check(!UnipileManualPublishService.validReady(future, future.sha256()));
        var unapproved = c("READY", true, false, "demo", List.of(a, b));
        check(!UnipileManualPublishService.validReady(unapproved, unapproved.sha256()));
        var empty = c("READY", true, true, "", List.of());
        check(!UnipileManualPublishService.validReady(empty, empty.sha256()));
        var text = c("READY", true, true, "demo", List.of());
        check(UnipileManualPublishService.validReady(text, text.sha256()));
        var invalid = c("READY", true, true, "demo", List.of(a, b, a));
        check(!UnipileManualPublishService.validReady(invalid, invalid.sha256()));
        var db = mock(JdbcTemplate.class);
        var manager = new DataSourceTransactionManager();
        UUID w = UUID.randomUUID(), g = UUID.randomUUID(), t = UUID.randomUUID();
        UUID other = UUID.randomUUID(), emptyWorkspace = UUID.randomUUID();
        when(db.queryForList("SELECT account_id FROM group_unipile_accounts WHERE workspace_id=?", String.class, w)).thenReturn(List.of("acc_offline", "acc_not_allowed"));
        when(db.queryForList("SELECT account_id FROM group_unipile_accounts WHERE workspace_id=?", String.class, other)).thenReturn(List.of("acc_other"));
        when(db.queryForList("SELECT account_id FROM group_unipile_accounts WHERE workspace_id=?", String.class, emptyWorkspace)).thenReturn(List.of());
        var accounts = new UnipileAccountService(db, manager, "acc_offline,acc_other", "offline-not-a-key");
        accounts.scope(w);
        accounts.scope(other);
        reject(HttpStatus.SERVICE_UNAVAILABLE, () -> accounts.scope(emptyWorkspace));
        reject(HttpStatus.FORBIDDEN, () -> accounts.checkGroup(w, g, "acc_other"));
        reject(HttpStatus.FORBIDDEN, () -> accounts.checkGroup(other, g, "acc_offline"));
        reject(HttpStatus.FORBIDDEN, () -> accounts.checkGroup(w, g, "acc_not_allowed"));
        var disabled = new UnipileManualPublishService(db, manager, accounts, "offline-not-a-key", false, false, false);
        var old = new UnipileManualPublishService(db, manager, accounts, "offline-not-a-key", true, true, false);
        var legacy = new UnipileManualPublishService(db, manager, accounts, "offline-not-a-key", true, false, true);
        var noKey = new UnipileManualPublishService(db, manager, accounts, "", true, false, false);
        var enabled = new UnipileManualPublishService(db, manager, accounts, "offline-not-a-key", true, false, false);
        for (var service : List.of(disabled, old, legacy, noKey)) {
            check(!service.config(w).enabled());
            reject(HttpStatus.SERVICE_UNAVAILABLE, () -> service.publish(w, g, t, ready.sha256(), true));
        }
        check(enabled.config(w).enabled());
        reject(HttpStatus.BAD_REQUEST, () -> enabled.publish(w, g, t, ready.sha256(), false));
        reject(HttpStatus.BAD_REQUEST, () -> enabled.publish(w, g, t, "wrong", true));
        reject(HttpStatus.BAD_REQUEST, () -> enabled.publish(w, null, t, ready.sha256(), true));
        reject(HttpStatus.BAD_REQUEST, () -> enabled.publish(w, g, null, ready.sha256(), true));
        reject(HttpStatus.SERVICE_UNAVAILABLE, () -> enabled.publish(emptyWorkspace, g, t, ready.sha256(), true));
        System.out.println("PASS: " + count + " Phase 2.4 offline guard checks");
    }
}
