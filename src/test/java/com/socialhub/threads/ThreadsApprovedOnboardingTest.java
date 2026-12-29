package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import com.socialhub.workspace.entity.Workspace;
import com.socialhub.workspace.repository.WorkspaceRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsApprovedOnboardingTest {
    private final UUID workspace=UUID.randomUUID(), user=UUID.randomUUID();
    private final SocialAccountRepository accounts=mock(SocialAccountRepository.class);
    private final WorkspaceRepository workspaces=mock(WorkspaceRepository.class);
    private final ThreadsPrivacyService privacy=mock(ThreadsPrivacyService.class);
    private final AccessService access=mock(AccessService.class);
    private final ThreadsOAuthPermission permission=mock(ThreadsOAuthPermission.class);
    private final HttpClient http=mock(HttpClient.class);
    private ThreadsAppRegistry registry(String quarantine, String approved) {
        return new ThreadsAppRegistry("123","primary-fixture","456","secondary-fixture","456",quarantine,approved);
    }
    private final ThreadsAppRegistry apps=registry("456",workspace.toString());
    private SocialAccount row(String issuer,String subject) {
        var a=new SocialAccount();
        a.id=UUID.randomUUID(); a.platform="THREADS"; a.status="CONNECTED";
        a.externalAccountId=subject; a.threadsOauthAppId=issuer;
        a.accessTokenEncrypted="old-placeholder"; a.displayName="same-name";
        return a;
    }
    private void rows(SocialAccount... rows) {
        when(accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")).thenReturn(List.of(rows));
        when(accounts.findThreadsIssuers(workspace)).thenReturn(Arrays.stream(rows).map(a->a.threadsOauthAppId).toList());
    }
    private ThreadsTokenStorage storage() {
        var s=new ThreadsTokenStorage(accounts,workspaces,privacy,apps);
        ReflectionTestUtils.setField(s,"tokenKey",Base64.getEncoder().encodeToString(new byte[32]));
        when(workspaces.findForThreadsOAuth(workspace)).thenReturn(Optional.of(new Workspace()));
        when(privacy.beforeGrant(eq("123"),anyString(),anyLong())).thenReturn("123");
        return s;
    }
    private ThreadsOAuthController controller(ThreadsTokenStorage storage) {
        var c=new ThreadsOAuthController(access,accounts,new ObjectMapper(),permission,storage,apps,null,http);
        ReflectionTestUtils.setField(c,"redirectUri","https://example.test/api/threads/oauth/callback");
        ReflectionTestUtils.setField(c,"stateSecret","fixture");
        ReflectionTestUtils.setField(c,"tokenKey","fixture");
        ReflectionTestUtils.setField(c,"frontendReturnUrl","https://example.test/accounts");
        ReflectionTestUtils.setField(c,"replyScopeEnabled",true);
        when(access.userId()).thenReturn(user);
        when(permission.canAdmin(workspace,user)).thenReturn(true);
        return c;
    }
    private String start(ThreadsOAuthController c) {
        URI loc=c.start(workspace,null,new MockHttpServletResponse()).getHeaders().getLocation();
        assertEquals("/api/threads/oauth/bridge",loc.getPath());
        String state=URLDecoder.decode(loc.getRawQuery().substring("state=".length()),StandardCharsets.UTF_8);
        assertTrue(c.bridge(state,new MockHttpServletResponse()).getHeaders().getLocation().toString().contains("client_id=123"));
        return state;
    }
    private String callback(ThreadsOAuthController c,String state) {
        var req=new MockHttpServletRequest();
        req.setCookies(new Cookie("threads_oauth_state",state));
        return c.callback("fixture-code",state,null,req,new MockHttpServletResponse()).getHeaders().getLocation().toString();
    }
    @SuppressWarnings("unchecked")
    private HttpResponse<String> response(String body) {
        HttpResponse<String> r=mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(200); when(r.body()).thenReturn(body);
        return r;
    }
    private void remote(String debuggerApp,String debuggerId) throws Exception {
        when(http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
        var shortResponse=response("{\"access_token\":\"short-test\",\"user_id\":\"888\"}");
        var longResponse=response("{\"access_token\":\"long-test\",\"expires_in\":3600}");
        var profile=response("{\"id\":\"888\",\"username\":\"same-name\"}");
        var debug=response("{\"data\":{\"is_valid\":true,\"app_id\":\""+debuggerApp+"\",\"user_id\":\""+debuggerId+"\",\"scopes\":[\"threads_basic\",\"threads_content_publish\",\"threads_manage_replies\"]}}");
        doReturn(shortResponse,longResponse,profile,debug).when(http).send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class));
    }
    @Test void onlyApprovedWorkspaceAndQuarantinedForeignIssuerAllowPrimary() {
        var legacy=row(null,"777"); var old=row("456","778"); var primary=row("123","888");
        assertTrue(apps.workspaceAllowsNewGrant(workspace,List.of(legacy,old,primary),"123"));
        assertFalse(apps.workspaceAllows(List.of(legacy,old,primary),"123"));
        assertFalse(apps.workspaceAllowsNewGrant(UUID.randomUUID(),List.of(legacy),"123"));
        assertFalse(registry("",""+workspace).workspaceAllowsNewGrant(workspace,List.of(old),"123"));
        assertFalse(registry("456","").workspaceAllowsNewGrant(workspace,List.of(old),"123"));
        assertFalse(apps.workspaceAllowsNewGrant(workspace,List.of(row("999","1")),"123"));
        assertFalse(apps.workspaceAllowsNewGrant(workspace,List.of(old),"456"));
        assertFalse(registry("123,456",workspace.toString()).workspaceAllowsNewGrant(workspace,List.of(old),"123"));
        assertFalse(new ThreadsAppRegistry("123","p","456","s","","456",workspace.toString())
                .workspaceAllowsNewGrant(workspace,List.of(legacy),"123"));
        assertFalse(new ThreadsAppRegistry("123","p","456","s","123","456",workspace.toString())
                .workspaceAllowsNewGrant(workspace,List.of(legacy,old),"123"));
        assertThrows(IllegalArgumentException.class,()->registry("456","invalid"));
    }
    @Test void verifiedCallbackCreatesDistinctLocalAccountEvenWithSameUsername() throws Exception {
        var old=row(null,"777"); var oldId=old.id; rows(old);
        var real=storage(); var c=controller(real);
        when(accounts.findThreadsForGrant(workspace,"888")).thenReturn(Optional.empty());
        remote("123","888");
        assertTrue(callback(c,start(c)).contains("threads=connected"));
        var captor=org.mockito.ArgumentCaptor.forClass(SocialAccount.class);
        verify(accounts).save(captor.capture());
        var saved=captor.getValue();
        assertNotSame(old,saved); assertNull(saved.id);
        assertEquals("123",saved.threadsOauthAppId); assertEquals("888",saved.externalAccountId);
        assertEquals("CONNECTED",saved.status);
        assertTrue(saved.accessTokenEncrypted.startsWith("aesgcm:v1:"));
        assertEquals(oldId,old.id); assertNull(old.threadsOauthAppId); assertEquals("old-placeholder",old.accessTokenEncrypted);
        verify(workspaces).findForThreadsOAuth(workspace);
        verify(accounts).hasThreadsBrandAssignment(workspace,"888");
    }
    @Test void debuggerWrongIssuerOrSubjectDoesNotPersist() throws Exception {
        rows(row(null,"777"));
        var mockStorage=mock(ThreadsTokenStorage.class);
        var c=controller(mockStorage);
        remote("456","888");
        assertTrue(callback(c,start(c)).contains("reply_identity_mismatch"));
        remote("123","999");
        assertTrue(callback(c,start(c)).contains("reply_identity_mismatch"));
        verifyNoInteractions(mockStorage);
    }
    @Test void rawSubjectCollisionAndOrphanBrandNeverAdoptHistory() throws Exception {
        var old=row(null,"777"); rows(old); var real=storage();
        when(accounts.findThreadsForGrant(workspace,"777")).thenReturn(Optional.of(old));
        assertFalse(real.save(workspace,"123","777","same-name","new-token",3600,3));
        when(accounts.findThreadsForGrant(workspace,"888")).thenReturn(Optional.empty());
        when(accounts.hasThreadsBrandAssignment(workspace,"888")).thenReturn(true);
        assertFalse(real.save(workspace,"123","888","same-name","new-token",3600,3));
        assertNull(old.threadsOauthAppId); assertEquals("old-placeholder",old.accessTokenEncrypted);
        verify(accounts,never()).save(any());
    }
    @Test void repeatedPrimaryGrantUpdatesOnlyOwnIdentityAndRejectsStaleGrant() throws Exception {
        var old=row(null,"777"); var current=row("123","888"); var id=current.id;
        rows(old,current); var real=storage();
        when(accounts.findThreadsForGrant(workspace,"888")).thenReturn(Optional.of(current));
        assertTrue(real.save(workspace,"123","888","same-name","new-token",3600,5));
        String currentToken=current.accessTokenEncrypted;
        assertFalse(real.save(workspace,"123","888","same-name","stale-token",3600,4));
        assertEquals(id,current.id); assertEquals(currentToken,current.accessTokenEncrypted);
        assertEquals("old-placeholder",old.accessTokenEncrypted);
        verify(accounts).save(same(current));
    }
    @Test void privacyRejectionOrForeignIssuerRaceBlocksStorage() throws Exception {
        rows(row(null,"777")); var real=storage();
        when(privacy.beforeGrant(eq("123"),eq("888"),anyLong())).thenThrow(new IllegalStateException("privacy"));
        assertThrows(IllegalStateException.class,()->real.save(workspace,"123","888","n","t",3600,3));
        rows(row("999","999"));
        assertFalse(real.save(workspace,"123","888","n","t",3600,3));
        verify(accounts,never()).save(any());
    }
    @Test void optionsAndReconnectRemainSeparate() {
        var old=row(null,"777"); rows(old);
        var c=controller(mock(ThreadsTokenStorage.class));
        var options=new ThreadsAppAvailabilityController(access,accounts,apps,null).connectOptions(workspace);
        assertEquals("READY_FOR_APPROVED_NEW_GRANT",options.apps().getFirst().decision());
        assertFalse(options.apps().getLast().canStartOAuth());
        when(accounts.findByIdAndWorkspaceIdAndPlatform(old.id,workspace,"THREADS")).thenReturn(Optional.of(old));
        assertTrue(c.reconnectStart(workspace,old.id,"primary").getHeaders().getLocation().toString().contains("cross_app_identity_review_required"));
        assertTrue(c.reconnectStart(workspace,old.id).getHeaders().getLocation().toString().contains("app_quarantined"));
        verifyNoInteractions(http);
        var health=new ThreadsAppAvailability(apps,null,new ObjectMapper(),null);
        assertFalse(health.allows(old));
        assertFalse(health.claimGate().matches(old));
        assertTrue(health.claimGate().sql().contains("NOT IN"));
    }
}
