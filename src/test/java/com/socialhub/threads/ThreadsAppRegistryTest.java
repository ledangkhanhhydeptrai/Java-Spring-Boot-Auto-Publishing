package com.socialhub.threads;

import com.socialhub.socialaccount.entity.SocialAccount;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ThreadsAppRegistryTest {
    private final ThreadsAppRegistry apps = new ThreadsAppRegistry("123", "one", "456", "two", "456");

    @Test void routesLegacyOnlyToExplicitlyConfiguredIssuer() {
        SocialAccount row = new SocialAccount();
        assertEquals("456", apps.forAccount(row).orElseThrow().id());
        assertNull(row.threadsOauthAppId);
        row.threadsOauthAppId = "123";
        assertEquals("123", apps.forAccount(row).orElseThrow().id());
        row.threadsOauthAppId = "999";
        assertTrue(apps.forAccount(row).isEmpty());
    }
    @Test void unknownLegacyNeverInheritsPrimary() {
        var unconfigured = new ThreadsAppRegistry("123", "one", "", "", "");
        assertTrue(unconfigured.forAccount(new SocialAccount()).isEmpty());
    }
    @Test void newAppSelectionDoesNotPermitCrossAppWorkspace() {
        assertEquals("123", apps.forNewGrant(null).orElseThrow().id());
        assertEquals("456", apps.forNewGrant("secondary").orElseThrow().id());
        assertTrue(apps.forNewGrant("wrong").isEmpty());
        assertTrue(apps.workspaceAllows(List.of(), "123"));
        assertFalse(apps.workspaceAllows(List.of(new SocialAccount()), "123"));
        assertTrue(apps.workspaceAllows(List.of(new SocialAccount()), "456"));
    }
    @Test void rejectsAmbiguousOrIncompleteConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new ThreadsAppRegistry("123","one","123","two","123"));
        assertThrows(IllegalArgumentException.class, () -> new ThreadsAppRegistry("123","one","456","one","123"));
        assertThrows(IllegalArgumentException.class, () -> new ThreadsAppRegistry("123","one","456","","123"));
        assertThrows(IllegalArgumentException.class, () -> new ThreadsAppRegistry("123","one","","","456"));
    }
}
