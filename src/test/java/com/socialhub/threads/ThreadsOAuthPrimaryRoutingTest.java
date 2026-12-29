package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsOAuthPrimaryRoutingTest {
    private final UUID workspace=UUID.randomUUID(), user=UUID.randomUUID();
    private final AccessService access=mock(AccessService.class);
    private final SocialAccountRepository accounts=mock(SocialAccountRepository.class);
    private final ThreadsOAuthPermission permission=mock(ThreadsOAuthPermission.class);
    private final ThreadsTokenStorage storage=mock(ThreadsTokenStorage.class);
    private final ThreadsAppAvailability health=mock(ThreadsAppAvailability.class);
    private final HttpClient http=mock(HttpClient.class);
    private final ThreadsAppRegistry apps=new ThreadsAppRegistry("123","primary-secret","456","secondary-secret","456");

    private ThreadsOAuthController controller(ThreadsAppRegistry registry) {
        var c=new ThreadsOAuthController(access,accounts,new ObjectMapper(),permission,storage,registry,health,http);
        ReflectionTestUtils.setField(c,"redirectUri","https://example.test/api/threads/oauth/callback");
        ReflectionTestUtils.setField(c,"stateSecret","fixture-secret");
        ReflectionTestUtils.setField(c,"tokenKey","fixture-key");
        ReflectionTestUtils.setField(c,"frontendReturnUrl","https://example.test/accounts");
        ReflectionTestUtils.setField(c,"replyScopeEnabled",true);
        when(access.userId()).thenReturn(user);
        when(permission.canAdmin(workspace,user)).thenReturn(true);
        return c;
    }
    private SocialAccount row(String issuer) {
        var a=new SocialAccount();
        a.id=UUID.randomUUID();a.platform="THREADS";a.externalAccountId="777";a.threadsOauthAppId=issuer;
        return a;
    }
    private void rows(SocialAccount... items) {
        when(accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")).thenReturn(List.of(items));
        when(accounts.findThreadsIssuers(workspace)).thenReturn(java.util.Arrays.stream(items).map(a->a.threadsOauthAppId).toList());
    }
    private String start(ThreadsOAuthController c,String key) {
        return c.start(workspace,key,new MockHttpServletResponse()).getHeaders().getLocation().toString();
    }
    private String state(String location) {
        assertEquals("/api/threads/oauth/bridge",URI.create(location).getPath());
        return URLDecoder.decode(URI.create(location).getRawQuery().substring("state=".length()),StandardCharsets.UTF_8);
    }
    private String bridge(ThreadsOAuthController c,String state) {
        return c.bridge(state,new MockHttpServletResponse()).getHeaders().getLocation().toString();
    }

    @Test void ordinaryConnectNeverSilentlySelectsFirstLegacyIssuer() {
        var c=controller(apps);
        rows(row(null));
        var location=start(c,null);
        assertTrue(location.contains("threads=account_app_mismatch"));
        assertFalse(location.contains("state="));
        assertTrue(start(c,"primary").contains("threads=account_app_mismatch"));
        verifyNoInteractions(http,storage,health);
    }

    @Test void emptyAndCompatiblePrimaryWorkspaceActuallySendPrimaryClientId() {
        var c=controller(apps);
        rows();
        assertTrue(bridge(c,state(start(c,null))).contains("client_id=123"));
        rows(row("123"));
        assertTrue(bridge(c,state(start(c,null))).contains("client_id=123"));
        verifyNoInteractions(http,storage,health);
    }

    @Test void explicitSecondaryRemainsAvailableForItsOwnWorkspaceButNotIfQuarantined() {
        var c=controller(apps);
        rows(row("456"));
        assertTrue(start(c,null).contains("threads=account_app_mismatch"));
        String issued=state(start(c,"secondary"));
        assertTrue(bridge(c,issued).contains("client_id=456"));
        var blocked=controller(new ThreadsAppRegistry("123","primary-secret","456","secondary-secret","456","456"));
        assertTrue(start(blocked,"secondary").contains("threads=app_quarantined"));
        assertTrue(bridge(blocked,issued).contains("threads=app_quarantined"));
        verifyNoInteractions(http,storage,health);
    }

    @Test void issuerChangeBetweenStartAndBridgeStopsBeforeProvider() {
        var c=controller(apps);
        rows();
        String issued=state(start(c,null));
        rows(row("456"));
        var response=new MockHttpServletResponse();
        var location=c.bridge(issued,response).getHeaders().getLocation().toString();
        assertTrue(location.contains("threads=account_app_mismatch"));
        assertNull(response.getHeader("Set-Cookie"));
        verifyNoInteractions(http,storage);
    }

    @Test void issuerChangeBetweenBridgeAndCallbackStopsBeforeCodeExchange() {
        var c=controller(apps);
        rows();
        String issued=state(start(c,null));
        assertTrue(bridge(c,issued).contains("client_id=123"));
        rows(row("456"));
        var request=new MockHttpServletRequest();
        request.setCookies(new Cookie("threads_oauth_state",issued));
        var location=c.callback("fixture-code",issued,null,request,new MockHttpServletResponse())
                .getHeaders().getLocation().toString();
        assertTrue(location.contains("threads=account_app_mismatch"));
        verifyNoInteractions(http,storage);
    }

    @Test void reconnectRemainsIssuerBoundAndCannotChoosePrimaryForLegacyAccount() {
        var c=controller(apps);
        var a=row(null);
        when(accounts.findByIdAndWorkspaceIdAndPlatform(a.id,workspace,"THREADS")).thenReturn(Optional.of(a));
        assertTrue(c.reconnectStart(workspace,a.id,"primary").getHeaders().getLocation().toString()
                .contains("threads=cross_app_identity_review_required"));
        String issued=state(c.reconnectStart(workspace,a.id).getHeaders().getLocation().toString());
        assertTrue(bridge(c,issued).contains("client_id=456"));
        verifyNoInteractions(http,storage);
    }

    @Test void readOnlyOptionsReportWorkspaceConflictAndQuarantine() {
        var registry=new ThreadsAppRegistry("123","primary-secret","456","secondary-secret","456","456");
        rows(row(null));
        var api=new ThreadsAppAvailabilityController(access,accounts,registry,new ThreadsAppAvailability(registry,null,new ObjectMapper(),null));
        var options=api.connectOptions(workspace);
        assertEquals("primary",options.defaultAppKey());
        assertEquals(1,options.threadsAccountCount());
        assertEquals(1L,options.unprovenIssuerCount());
        assertEquals("WORKSPACE_ISSUER_CONFLICT",options.apps().getFirst().decision());
        assertFalse(options.apps().getFirst().canStartOAuth());
        assertEquals("APP_QUARANTINED",options.apps().getLast().decision());
        rows();
        assertTrue(api.connectOptions(workspace).apps().getFirst().canStartOAuth());
        verify(access,times(2)).admin(workspace);
        verifyNoInteractions(health,storage,http);
    }

    @Test void unknownOrMixedIssuerCannotStartThroughEitherApp() {
        var c=controller(apps);
        rows(row("999"));
        assertTrue(start(c,null).contains("threads=account_app_mismatch"));
        assertTrue(start(c,"secondary").contains("threads=account_app_mismatch"));
        rows(row("123"),row("456"));
        assertTrue(start(c,null).contains("threads=account_app_mismatch"));
        assertTrue(start(c,"secondary").contains("threads=account_app_mismatch"));
        verifyNoInteractions(http,storage);
    }
}
