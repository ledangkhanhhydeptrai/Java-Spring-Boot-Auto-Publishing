package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import com.socialhub.workspace.repository.WorkspaceRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsReconnectTest {
    private final UUID workspace = UUID.randomUUID();
    private final UUID accountId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final SocialAccountRepository accounts = mock(SocialAccountRepository.class);
    private final AccessService access = mock(AccessService.class);
    private final ThreadsOAuthPermission permission = mock(ThreadsOAuthPermission.class);
    private final ThreadsTokenStorage storage = mock(ThreadsTokenStorage.class);
    private final ObjectMapper json = new ObjectMapper();
    private ThreadsOAuthController controller;

    @BeforeEach
    void setup() {
        controller = new ThreadsOAuthController(access, accounts, json, permission, storage);
        ReflectionTestUtils.setField(controller, "appId", "test-app");
        ReflectionTestUtils.setField(controller, "appSecret", "test-secret");
        ReflectionTestUtils.setField(controller, "redirectUri", "https://example.test/api/threads/oauth/callback");
        ReflectionTestUtils.setField(controller, "stateSecret", "test-state-secret");
        ReflectionTestUtils.setField(controller, "tokenKey", "test-key");
        ReflectionTestUtils.setField(controller, "frontendReturnUrl", "https://example.test/social-accounts");
        ReflectionTestUtils.setField(controller, "replyScopeEnabled", true);
        when(access.userId()).thenReturn(userId);
        when(permission.canAdmin(workspace, userId)).thenReturn(true);
    }

    private SocialAccount account() {
        SocialAccount a = new SocialAccount();
        a.id = accountId;
        a.platform = "THREADS";
        a.externalAccountId = "12345";
        a.accessTokenEncrypted = "old-token";
        return a;
    }

    private String state() {
        when(accounts.findByIdAndWorkspaceIdAndPlatform(accountId, workspace, "THREADS"))
                .thenReturn(Optional.of(account()));
        URI location = controller.reconnectStart(workspace, accountId).getHeaders().getLocation();
        assertNotNull(location);
        return URLDecoder.decode(location.getRawQuery().substring("state=".length()), StandardCharsets.UTF_8);
    }

    @Test void reconnectStartSignsSelectedAccountAndRequestsScope() {
        String state = state();
        verify(access).admin(workspace);
        String payload = new String(Base64.getUrlDecoder().decode(state.split("\\.")[0]), StandardCharsets.UTF_8);
        assertTrue(payload.startsWith(workspace + ":" + userId + ":"));
        assertTrue(payload.endsWith(":" + accountId));
        var response = controller.bridge(state, new MockHttpServletResponse());
        assertTrue(response.getHeaders().getLocation().toString().contains("threads_manage_replies"));
        assertThrows(ResponseStatusException.class,
                () -> controller.bridge(state + "tampered", new MockHttpServletResponse()));
    }

    @Test void missingAccountAndDisabledScopeNeverStartOAuth() {
        var missing = controller.reconnectStart(workspace, accountId);
        assertTrue(missing.getHeaders().getLocation().toString().contains("account_missing"));
        ReflectionTestUtils.setField(controller, "replyScopeEnabled", false);
        var disabled = controller.reconnectStart(workspace, accountId);
        assertTrue(disabled.getHeaders().getLocation().toString().contains("reply_scope_disabled"));
        verifyNoInteractions(storage);
    }

    @Test void deniedCallbackRetainsWorkspaceAndNeverWrites() {
        String state = state();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie("threads_oauth_state", state));
        var response = controller.callback(null, state, "access_denied", request, new MockHttpServletResponse());
        assertTrue(response.getHeaders().getLocation().toString().contains("threads=denied"));
        assertTrue(response.getHeaders().getLocation().toString().contains("workspaceId=" + workspace));
        verifyNoInteractions(storage);
    }

    @Test void removedAdminCannotReconnect() {
        String state = state();
        when(permission.canAdmin(workspace, userId)).thenReturn(false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie("threads_oauth_state", state));
        var response = controller.callback("code", state, null, request, new MockHttpServletResponse());
        assertTrue(response.getHeaders().getLocation().toString().contains("threads=access_denied"));
        verifyNoInteractions(storage);
    }

    @Test void updateExistingIdOnlyAndRejectMismatchOrMissing() throws Exception {
        ThreadsPrivacyService privacy = mock(ThreadsPrivacyService.class);
        when(privacy.beforeGrant(anyString(), anyLong())).thenReturn("123");
        ThreadsTokenStorage real = new ThreadsTokenStorage(accounts, mock(WorkspaceRepository.class), privacy);
        ReflectionTestUtils.setField(real, "tokenKey", Base64.getEncoder().encodeToString(new byte[32]));
        SocialAccount selected = account();
        when(accounts.findThreadsForReconnect(workspace, accountId)).thenReturn(Optional.of(selected));
        assertFalse(real.reconnect(workspace, accountId, "wrong-id", "name", "new-token", 3600, 1L));
        assertEquals("old-token", selected.accessTokenEncrypted);
        verify(accounts, never()).save(any());
        assertTrue(real.reconnect(workspace, accountId, "12345", "name", "new-token", 3600, 1L));
        assertEquals(accountId, selected.id);
        assertEquals("12345", selected.externalAccountId);
        assertEquals("CONNECTED", selected.status);
        assertEquals("123", selected.threadsOauthAppId);
        assertEquals(java.time.Instant.ofEpochSecond(1), selected.threadsOauthGrantStartedAt.toInstant());
        assertTrue(selected.accessTokenEncrypted.startsWith("aesgcm:v1:"));
        verify(accounts).save(same(selected));
        when(accounts.findThreadsForReconnect(workspace, accountId)).thenReturn(Optional.empty());
        assertFalse(real.reconnect(workspace, accountId, "12345", "name", "token2", 3600, 1L));
        verify(accounts, times(1)).save(any());
    }

    @Test void verifiedGrantRequiresAllScopesAndExactIdentity() throws Exception {
        var data = json.readTree("""
                {"data":{"is_valid":true,"app_id":"test-app","user_id":"12345",
                "scopes":["threads_basic","threads_content_publish","threads_manage_replies"]}}
                """);
        assertTrue(ThreadsReplyGrant.hasReplyGrant(data,"test-app","12345"));
        assertFalse(ThreadsReplyGrant.hasReplyGrant(data,"other-app","12345"));
        assertFalse(ThreadsReplyGrant.hasReplyGrant(data,"test-app","wrong"));
        var missing = json.readTree("""
                {"data":{"is_valid":true,"app_id":"test-app","user_id":"12345",
                "scopes":["threads_basic","threads_content_publish"]}}
                """);
        assertFalse(ThreadsReplyGrant.hasReplyGrant(missing,"test-app","12345"));
    }
}
