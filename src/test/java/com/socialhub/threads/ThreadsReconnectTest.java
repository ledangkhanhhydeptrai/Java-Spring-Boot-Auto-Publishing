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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
    private final ThreadsAppRegistry apps = new ThreadsAppRegistry("123", "test-secret", "456", "other-secret", "123");
    private ThreadsOAuthController controller;
    private final HttpClient http = mock(HttpClient.class);

    @BeforeEach
    void setup() {
        controller = new ThreadsOAuthController(access, accounts, json, permission, storage, apps, http);
        lenient().when(http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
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
        when(privacy.beforeGrant(eq("123"), anyString(), anyLong())).thenReturn("123");
        ThreadsTokenStorage real = new ThreadsTokenStorage(accounts, mock(WorkspaceRepository.class), privacy, apps);
        ReflectionTestUtils.setField(real, "tokenKey", Base64.getEncoder().encodeToString(new byte[32]));
        SocialAccount selected = account();
        when(accounts.findThreadsForReconnect(workspace, accountId)).thenReturn(Optional.of(selected));
        String fingerprint = ThreadsReconnectIdentity.fingerprint(selected);
        assertFalse(real.reconnect(workspace, accountId, "123", "wrong-id", "name", "new-token", 3600, 1L, fingerprint));
        assertFalse(real.reconnect(workspace, accountId, "456", "12345", "name", "new-token", 3600, 1L, fingerprint));
        assertEquals("old-token", selected.accessTokenEncrypted);
        verify(accounts, never()).save(any());
        assertTrue(real.reconnect(workspace, accountId, "123", "12345", "name", "new-token", 3600, 1L, fingerprint));
        assertEquals(accountId, selected.id);
        assertEquals("12345", selected.externalAccountId);
        assertEquals("CONNECTED", selected.status);
        assertEquals("123", selected.threadsOauthAppId);
        assertEquals(java.time.Instant.ofEpochSecond(1), selected.threadsOauthGrantStartedAt.toInstant());
        assertTrue(selected.accessTokenEncrypted.startsWith("aesgcm:v1:"));
        verify(accounts).save(same(selected));
        String currentToken = selected.accessTokenEncrypted;
        assertFalse(real.reconnect(workspace, accountId, "123", "12345", "name", "late-token", 3600, 1L, fingerprint));
        assertEquals(currentToken, selected.accessTokenEncrypted);
        when(accounts.findThreadsForReconnect(workspace, accountId)).thenReturn(Optional.empty());
        assertFalse(real.reconnect(workspace, accountId, "123", "12345", "name", "token2", 3600, 1L, fingerprint));
        verify(accounts, times(1)).save(any());
    }

    @Test void ordinaryConnectCannotCreateCompetingIdentityInLegacyWorkspace() throws Exception {
        var privacy = mock(ThreadsPrivacyService.class);
        var workspaces = mock(WorkspaceRepository.class);
        var real = new ThreadsTokenStorage(accounts, workspaces, privacy, apps);
        when(workspaces.findForThreadsOAuth(workspace)).thenReturn(Optional.of(new com.socialhub.workspace.entity.Workspace()));
        when(accounts.findThreadsIssuers(workspace)).thenReturn(java.util.Collections.singletonList(null));
        assertFalse(real.save(workspace, "456", "99999", "new-name", "token", 3600, 1L));
        verifyNoInteractions(privacy);
        verify(accounts, never()).save(any());
    }

    @Test void reconnectUsesProvenIssuerAndLegacyUsesExplicitIssuer() {
        SocialAccount linked = account();
        linked.threadsOauthAppId = "456";
        when(accounts.findByIdAndWorkspaceIdAndPlatform(accountId, workspace, "THREADS"))
                .thenReturn(Optional.of(linked));
        URI url = controller.reconnectStart(workspace, accountId).getHeaders().getLocation();
        String state = URLDecoder.decode(url.getRawQuery().substring("state=".length()), StandardCharsets.UTF_8);
        assertTrue(controller.bridge(state, new MockHttpServletResponse()).getHeaders().getLocation().toString().contains("client_id=456"));
        assertTrue(controller.bridge(state(), new MockHttpServletResponse()).getHeaders().getLocation().toString().contains("client_id=123"));
    }

    @Test void newAppCannotBeSelectedInsideLegacyWorkspace() {
        when(accounts.findByWorkspaceIdAndPlatform(workspace, "THREADS")).thenReturn(java.util.List.of(account()));
        var result = controller.start(workspace, "secondary", new MockHttpServletResponse());
        assertTrue(result.getHeaders().getLocation().toString().contains("account_app_mismatch"));
        verifyNoInteractions(storage);
    }

    @Test void appIssuerChangeBeforeCallbackCannotReplaceTarget() {
        String state = state();
        var target = account();
        target.threadsOauthAppId = "456";
        when(accounts.findByIdAndWorkspaceIdAndPlatform(accountId, workspace, "THREADS")).thenReturn(Optional.of(target));
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("threads_oauth_state", state));
        assertTrue(controller.callback("code", state, null, request, new MockHttpServletResponse())
                .getHeaders().getLocation().toString().contains("account_app_mismatch"));
        verifyNoInteractions(storage);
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
        assertEquals(ThreadsReplyGrant.Outcome.VERIFIED, ThreadsReplyGrant.classify(missing,"test-app","12345",false));
    }

    private MockHttpServletRequest request(String state) {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("threads_oauth_state", state));
        return request;
    }
    @SuppressWarnings("unchecked")
    private HttpResponse<String> response(int status, String body) {
        HttpResponse<String> result = mock(HttpResponse.class);
        when(result.statusCode()).thenReturn(status);
        when(result.body()).thenReturn(body);
        return result;
    }
    private static HttpResponse.BodyHandler<String> anyBodyHandler() {
        return org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any();
    }
    private String callback(String state) {
        return controller.callback("auth-code", state, null, request(state), new MockHttpServletResponse())
                .getHeaders().getLocation().toString();
    }

    @Test void explicitlySelectingOtherAppDoesNotStartOAuthEvenWithSameUsernameOrId() throws Exception {
        when(accounts.findByIdAndWorkspaceIdAndPlatform(accountId, workspace, "THREADS"))
                .thenReturn(Optional.of(account()));
        var result = controller.reconnectStart(workspace, accountId, "secondary");
        assertTrue(result.getHeaders().getLocation().toString().contains("cross_app_identity_review_required"));
        verifyNoInteractions(storage);
        verify(http, never()).send(any(HttpRequest.class), anyBodyHandler());
    }

    @Test void changedGrantBeforeCallbackCannotOverwriteNewCredentials() throws Exception {
        String state = state();
        var replacement = account();
        replacement.accessTokenEncrypted = "rotated";
        when(accounts.findByIdAndWorkspaceIdAndPlatform(accountId, workspace, "THREADS"))
                .thenReturn(Optional.of(replacement));
        assertTrue(callback(state).contains("reconnect_target_changed"));
        verify(http, never()).send(any(HttpRequest.class), anyBodyHandler());
        verifyNoInteractions(storage);
    }

    @Test void missingOrDifferentExchangeSubjectNeverWrites() throws Exception {
        String state = state();
        doReturn(response(200, "{\"access_token\":\"fixture\",\"user_id\":\"99999\"}"))
                .when(http).send(any(HttpRequest.class), anyBodyHandler());
        assertTrue(callback(state).contains("account_mismatch"));
        verify(http, times(1)).send(any(HttpRequest.class), anyBodyHandler());
        verifyNoInteractions(storage);
    }

    @Test void providerRejectsLongExchangeNoFallbackOrCrossApp() throws Exception {
        String state = state();
        doReturn(
                response(200, "{\"access_token\":\"short\",\"user_id\":\"12345\"}"),
                response(400, "{\"error\":{\"code\":200}}")).when(http).send(any(HttpRequest.class), anyBodyHandler());
        assertTrue(callback(state).contains("long_token_exchange_failed"));
        verify(http, times(2)).send(any(HttpRequest.class), anyBodyHandler());
        verifyNoInteractions(storage);
    }

    @Test void profileMustMatchExchangeBeforeGrantIsStored() throws Exception {
        String state = state();
        doReturn(
                response(200, "{\"access_token\":\"short\",\"user_id\":\"12345\"}"),
                response(200, "{\"access_token\":\"long\",\"expires_in\":3600}"),
                response(200, "{\"id\":\"99999\",\"username\":\"same-name\"}")).when(http).send(any(HttpRequest.class), anyBodyHandler());
        assertTrue(callback(state).contains("account_mismatch"));
        verifyNoInteractions(storage);
    }

    @Test void freshSameAppExchangeProfileAndDebuggerMustAgree() throws Exception {
        String state = state();
        doReturn(
                response(200, "{\"access_token\":\"short\",\"user_id\":\"12345\"}"),
                response(200, "{\"access_token\":\"long\",\"expires_in\":3600}"),
                response(200, "{\"id\":\"12345\",\"username\":\"new-name\"}"),
                response(200, "{\"data\":{\"is_valid\":true,\"app_id\":\"123\",\"user_id\":\"12345\","
                        + "\"scopes\":[\"threads_basic\",\"threads_content_publish\",\"threads_manage_replies\"]}}")).when(http).send(any(HttpRequest.class), anyBodyHandler());
        when(storage.reconnect(eq(workspace), eq(accountId), eq("123"), eq("12345"), eq("new-name"), eq("long"),
                eq(3600L), anyLong(), eq(ThreadsReconnectIdentity.fingerprint(account())))).thenReturn(true);
        assertTrue(callback(state).contains("reauthorized"));
        verify(storage).reconnect(eq(workspace), eq(accountId), eq("123"), eq("12345"), eq("new-name"), eq("long"),
                eq(3600L), anyLong(), eq(ThreadsReconnectIdentity.fingerprint(account())));
        verify(http, times(4)).send(any(HttpRequest.class), anyBodyHandler());
    }

    @Test void debuggerErrorDoesNotBecomeProofEvenWithValidLookingData() throws Exception {
        var nested = json.readTree("""
                {"data":{"is_valid":true,"app_id":"123","user_id":"12345",
                "error":{"code":200},"scopes":["threads_basic","threads_content_publish","threads_manage_replies"]}}
                """);
        assertFalse(ThreadsReplyGrant.hasReplyGrant(nested,"123","12345"));
    }

    @Test void policyRejectionOn5xxMustNotRetryDebugger() throws Exception {
        doReturn(response(503, "{\"error\":{\"code\":200,\"error_subcode\":5258006}}"))
                .when(http).send(any(HttpRequest.class), anyBodyHandler());
        var result = ThreadsReplyGrant.verify(http,json,"123","secret","12345","fixture",true);
        assertEquals(ThreadsReplyGrant.Outcome.PROVIDER_REJECTED,result.outcome());
        assertEquals(5258006,result.subcode());
        verify(http,times(1)).send(any(HttpRequest.class),anyBodyHandler());
    }
}
