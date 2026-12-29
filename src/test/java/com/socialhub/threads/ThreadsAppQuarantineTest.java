package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import com.socialhub.workspace.repository.WorkspaceRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsAppQuarantineTest {
    private final ThreadsAppRegistry apps = new ThreadsAppRegistry("123","one","456","two","456","456");
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ThreadsAppAvailability health = new ThreadsAppAvailability(apps,db,new ObjectMapper(),mock(ThreadsEgressRoutes.class));
    private SocialAccount account(String issuer) {
        var a = new SocialAccount();
        a.id=UUID.randomUUID(); a.platform="THREADS"; a.status="CONNECTED";
        a.threadsOauthAppId=issuer; a.externalAccountId="777"; a.accessTokenEncrypted="cipher-fixture";
        a.tokenExpiresAt=OffsetDateTime.now().plusHours(1);
        a.threadsOauthGrantStartedAt=issuer==null?null:OffsetDateTime.now().minusMinutes(1);
        return a;
    }
    private ThreadsAppAvailability.Sample sample(SocialAccount a) {
        return new ThreadsAppAvailability.Sample(a.id,a.threadsOauthAppId,a.externalAccountId,
                a.accessTokenEncrypted,a.tokenExpiresAt,a.threadsOauthGrantStartedAt);
    }
    private ThreadsReplyGrant.Verification v(ThreadsReplyGrant.Outcome outcome,int http,int code,int subcode) {
        return new ThreadsReplyGrant.Verification(outcome,http,code,subcode);
    }

    @Test void quarantineIsExplicitValidatedAndRegisteredForPrivacy() {
        assertTrue(apps.isQuarantined(null));
        assertTrue(apps.isQuarantined("456"));
        assertFalse(apps.mayUse("456"));
        assertTrue(apps.mayUse("123"));
        assertTrue(apps.byId("456").isPresent()); // privacy callback still needs signing key
        assertEquals(2,apps.configured().size());
        assertFalse(apps.workspaceAllowsIssuers(Collections.singletonList(null),"123"));
        assertFalse(apps.workspaceAllowsIssuers(List.of(),"456"));
        assertThrows(IllegalArgumentException.class,()->new ThreadsAppRegistry("123","one","456","two","456","999"));
        assertThrows(IllegalArgumentException.class,()->new ThreadsAppRegistry("123","one","456","two","456","456,456"));
        assertThrows(IllegalArgumentException.class,()->new ThreadsAppRegistry("123","one","456","two","456","456,"));
    }

    @Test void gateCannotBeDisabledForQuarantinedLegacyOrProvenIssuer() {
        var legacy=account(null);
        var old=account("456");
        var other=account("123");
        var gate=health.claimGate();
        assertTrue(gate.sql().contains("COALESCE(a.threads_oauth_app_id,CAST(? AS varchar)) NOT IN"));
        assertArrayEquals(new Object[]{"456","456"},gate.args());
        assertFalse(gate.matches(legacy)); assertFalse(gate.matches(old)); assertTrue(gate.matches(other));
        assertFalse(health.allows(legacy)); assertFalse(health.allows(old)); assertTrue(health.allows(other));
        assertEquals(ThreadsAppAvailability.State.QUARANTINED,health.status(null).state());
        assertEquals(ThreadsAppAvailability.State.QUARANTINED,health.grantStatus(old).state());
        verifyNoInteractions(db);
    }

    @Test void quarantinedAppNeverProbesOrAdmitsEvenWithStaleSuccess() {
        ReflectionTestUtils.setField(health,"enabled",true);
        var legacy=account(null);
        health.tick(apps.byId("456").orElseThrow());
        health.probe(apps.byId("456").orElseThrow());
        health.recordProbe("456",sample(legacy),v(ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1));
        health.observe("456",ThreadsAppAvailability.State.HEALTHY);
        assertFalse(health.allows(legacy));
        assertNull(health.grantDiagnostic(legacy));
        assertNull(health.lastCycleAt("456"));
        assertEquals(" AND FALSE ",health.claimGate().sql());
        verifyNoInteractions(db);
    }

    @Test void sameExactGrantCanRecoverTechnicalFailureButNotPolicyRejection() {
        ReflectionTestUtils.setField(health,"enabled",true);
        var a=account("123");
        health.observe("123",ThreadsAppAvailability.State.HEALTHY);
        health.recordProbe("123",sample(a),v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,-1,-1));
        assertFalse(health.allows(a));
        health.recordProbe("123",sample(a),v(ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1));
        assertTrue(health.allows(a));
        assertFalse(health.claimGate().matches(account(null)));
        health.recordProbe("123",sample(a),v(ThreadsReplyGrant.Outcome.PROVIDER_REJECTED,400,200,5258006));
        health.recordProbe("123",sample(a),v(ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1));
        assertFalse(health.allows(a));
        assertEquals(ThreadsAppAvailability.State.CHECK_REQUIRED,health.grantStatus(a).state());
    }

    @Test void unknownProviderCodeIsNotTreatedAsPurelyTechnical() {
        assertEquals(ThreadsAppAvailability.State.CHECK_REQUIRED,ThreadsAppAvailability.classify(
                List.of(v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,368,-1))));
        assertEquals(ThreadsAppAvailability.State.CHECK_REQUIRED,ThreadsAppAvailability.classify(
                List.of(v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,-1,999))));
    }

    @Test void routeGuardBlocksAccountBoundReadsBeforeResolvingEgress() {
        var routes=new ThreadsEgressRoutes(db,new ObjectMapper(),"",apps);
        var id=UUID.randomUUID();
        String lookup="SELECT threads_oauth_app_id FROM social_accounts WHERE id=? AND platform='THREADS'";
        when(db.query(eq(lookup),org.mockito.ArgumentMatchers.<RowMapper<String>>any(),eq(id)))
                .thenReturn(Collections.singletonList(null),List.of("456"),List.of(),List.of("123"));
        for(int i=0;i<3;i++) assertThrows(IllegalStateException.class,()->routes.forAccount(id));
        verify(db,times(3)).query(eq(lookup),org.mockito.ArgumentMatchers.<RowMapper<String>>any(),eq(id));
        verifyNoMoreInteractions(db);
        when(db.query(eq("SELECT proxy_key FROM threads_egress_bindings WHERE account_id=?"),
                org.mockito.ArgumentMatchers.<RowMapper<String>>any(),eq(id))).thenReturn(List.of());
        assertNotNull(routes.forAccount(id));
    }

    @Test void storageRefusesQuarantinedAppBeforeTouchingDatabaseOrPrivacyGrant() throws Exception {
        var repo=mock(SocialAccountRepository.class);
        var workspaces=mock(WorkspaceRepository.class);
        var privacy=mock(ThreadsPrivacyService.class);
        var store=new ThreadsTokenStorage(repo,workspaces,privacy,apps);
        UUID w=UUID.randomUUID();
        assertFalse(store.save(w,"456","777","fixture","token",3600,1));
        assertFalse(store.reconnect(w,UUID.randomUUID(),"456","777","fixture","token",3600,1,"fixture"));
        verifyNoInteractions(repo,workspaces,privacy);
    }

    @Test void oauthStartAndAlreadyIssuedStateCannotUseQuarantinedApp() throws Exception {
        var repo=mock(SocialAccountRepository.class);
        var access=mock(AccessService.class);
        var permission=mock(ThreadsOAuthPermission.class);
        var store=mock(ThreadsTokenStorage.class);
        var http=mock(HttpClient.class);
        UUID w=UUID.randomUUID(), user=UUID.randomUUID();
        var a=account(null);
        when(access.userId()).thenReturn(user);
        when(permission.canAdmin(w,user)).thenReturn(true);
        when(repo.findByIdAndWorkspaceIdAndPlatform(a.id,w,"THREADS")).thenReturn(Optional.of(a));
        var before=new ThreadsOAuthController(access,repo,new ObjectMapper(),permission,store,
                new ThreadsAppRegistry("123","one","456","two","456"),http);
        var after=new ThreadsOAuthController(access,repo,new ObjectMapper(),permission,store,apps,http);
        for(var c:List.of(before,after)) {
            ReflectionTestUtils.setField(c,"redirectUri","https://example.test/api/threads/oauth/callback");
            ReflectionTestUtils.setField(c,"stateSecret","state-fixture");
            ReflectionTestUtils.setField(c,"tokenKey","key-fixture");
            ReflectionTestUtils.setField(c,"frontendReturnUrl","https://example.test/accounts");
            ReflectionTestUtils.setField(c,"replyScopeEnabled",true);
        }
        var state=URLDecoder.decode(before.reconnectStart(w,a.id).getHeaders().getLocation()
                .getRawQuery().substring("state=".length()),StandardCharsets.UTF_8);
        assertTrue(after.reconnectStart(w,a.id).getHeaders().getLocation().toString().contains("app_quarantined"));
        assertTrue(after.bridge(state,new MockHttpServletResponse()).getHeaders().getLocation().toString().contains("app_quarantined"));
        var request=new MockHttpServletRequest();
        request.setCookies(new Cookie("threads_oauth_state",state));
        assertTrue(after.callback("code",state,null,request,new MockHttpServletResponse())
                .getHeaders().getLocation().toString().contains("app_quarantined"));
        verifyNoInteractions(store);
        verify(http,never()).send(any(),any());
    }

    @Test void separateAppWorkerDoesNotWaitForSlowApp() throws Exception {
        var two=new ThreadsAppRegistry("123","one","456","two","456");
        var slow=new CountDownLatch(1);
        var fast=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var fake=new JdbcTemplate() {
            @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args) {
                if ("123".equals(args[0])) {
                    slow.countDown();
                    try { release.await(8,TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                } else fast.countDown();
                return List.of();
            }
        };
        var workers=new ThreadsAppAvailability(two,fake,new ObjectMapper(),mock(ThreadsEgressRoutes.class));
        ReflectionTestUtils.setField(workers,"enabled",true);
        workers.start();
        try {
            assertTrue(slow.await(5,TimeUnit.SECONDS));
            assertTrue(fast.await(2,TimeUnit.SECONDS));
        } finally {
            release.countDown();
            workers.stop();
        }
        assertFalse(workers.isRunning());
    }

    @Test void reconnectPlanShowsQuarantineWithoutAllowingCrossAppSwitch() {
        var repo=mock(SocialAccountRepository.class);
        var access=mock(AccessService.class);
        UUID w=UUID.randomUUID();
        when(repo.findByWorkspaceIdAndPlatform(w,"THREADS")).thenReturn(List.of(account(null),account("123")));
        var api=new ThreadsAppAvailabilityController(access,repo,apps,health);
        var plans=api.reconnectPlan(w,"primary");
        assertEquals("SOURCE_APP_QUARANTINED",plans.getFirst().decision());
        assertFalse(plans.getFirst().automaticSwitchAllowed());
        assertEquals("SAME_APP_REAUTHORIZATION",plans.getLast().decision());
        assertEquals("TARGET_APP_QUARANTINED",api.reconnectPlan(w,"secondary").getLast().decision());
        assertEquals("QUARANTINED",api.snapshot(w).getFirst().appHealth());
        verifyNoInteractions(db);
    }
}
