package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsNewOAuthFallbackTest {
    final ThreadsAppRegistry apps=new ThreadsAppRegistry("123","one","456","two","123");
    final JdbcTemplate db=mock(JdbcTemplate.class);
    final ThreadsAppAvailability availability=new ThreadsAppAvailability(apps,db,new ObjectMapper(),mock(ThreadsEgressRoutes.class));
    int subject=100;
    ThreadsAppAvailability.Sample sample(String issuer) {
        var now=OffsetDateTime.now();
        return new ThreadsAppAvailability.Sample(UUID.randomUUID(),issuer,String.valueOf(subject++),"cipher-"+UUID.randomUUID(),now.plusHours(1),now.minusMinutes(1));
    }
    void proof(ThreadsAppAvailability.Sample s,ThreadsReplyGrant.Outcome o,int http,int code,int subcode) {
        availability.recordProbe(s.issuer(),s,new ThreadsReplyGrant.Verification(o,http,code,subcode));
    }
    @Test void onlyCompletePureTechnicalEvidenceSupportsNewOAuthFallback() {
        ReflectionTestUtils.setField(availability,"enabled",true);
        var a=sample("123");var b=sample("123");var c=sample("456");
        proof(a,ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,-1,-1);
        proof(b,ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,-1,-1);
        proof(c,ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1);
        availability.observe("123",ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE);
        availability.observe("456",ThreadsAppAvailability.State.HEALTHY);
        when(db.query(eq(ThreadsAppAvailability.SAMPLE_SQL),org.mockito.ArgumentMatchers.<RowMapper<ThreadsAppAvailability.Sample>>any(),
                eq("123"),eq(true),eq("123"))).thenReturn(List.of(a,b));
        when(db.query(eq(ThreadsAppAvailability.SAMPLE_SQL),org.mockito.ArgumentMatchers.<RowMapper<ThreadsAppAvailability.Sample>>any(),
                eq("456"),eq(false),eq("456"))).thenReturn(List.of(c));
        when(db.queryForObject(anyString(),eq(Long.class),eq("123"),eq(true))).thenReturn(2L,3L,2L);
        assertTrue(availability.canFallbackNewOAuth("123","456"));
        assertFalse(availability.canFallbackNewOAuth("123","456")); // excluded/unknown source
        proof(b,ThreadsReplyGrant.Outcome.PROVIDER_REJECTED,400,200,5258006);
        assertFalse(availability.canFallbackNewOAuth("123","456")); // policy always closes
    }

    @Test void quarantineAndDisabledHealthNeverSelectBackup() {
        assertFalse(availability.canFallbackNewOAuth("123","456"));
        var quarantined=new ThreadsAppRegistry("123","one","456","two","123","123");
        var health=new ThreadsAppAvailability(quarantined,db,new ObjectMapper(),mock(ThreadsEgressRoutes.class));
        ReflectionTestUtils.setField(health,"enabled",true);
        assertFalse(health.canFallbackNewOAuth("123","456"));
        verifyNoInteractions(db);
    }

    @Test void automaticAppSelectionOnlyForEmptyWorkspaceAndImplicitApp() {
        var access=mock(AccessService.class);
        var accounts=mock(SocialAccountRepository.class);
        var health=mock(ThreadsAppAvailability.class);
        var http=mock(HttpClient.class);
        var storage=mock(ThreadsTokenStorage.class);
        var controller=new ThreadsOAuthController(access,accounts,new ObjectMapper(),mock(ThreadsOAuthPermission.class),storage,apps,health,http);
        ReflectionTestUtils.setField(controller,"redirectUri","https://example.test/api/threads/oauth/callback");
        ReflectionTestUtils.setField(controller,"stateSecret","fixture-secret");
        ReflectionTestUtils.setField(controller,"tokenKey","fixture-key");
        ReflectionTestUtils.setField(controller,"frontendReturnUrl","https://example.test/accounts");
        UUID workspace=UUID.randomUUID();
        when(access.userId()).thenReturn(UUID.randomUUID());
        when(accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")).thenReturn(List.of());
        when(health.canFallbackNewOAuth("123","456")).thenReturn(true);
        assertEquals("123",issuer(controller,workspace,null)); // default off
        ReflectionTestUtils.setField(controller,"newOAuthFallbackEnabled",true);
        assertEquals("456",issuer(controller,workspace,null));
        assertEquals("123",issuer(controller,workspace,"primary"));
        var existing=new SocialAccount();existing.id=UUID.randomUUID();existing.threadsOauthAppId="123";
        when(accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")).thenReturn(List.of(existing));
        assertEquals("123",issuer(controller,workspace,null));
        verify(health,times(1)).canFallbackNewOAuth("123","456");
        verifyNoInteractions(storage,http);
    }

    private String issuer(ThreadsOAuthController controller,UUID workspace,String appKey) {
        var response=controller.start(workspace,appKey,new MockHttpServletResponse());
        String query=response.getHeaders().getLocation().getRawQuery();
        String state=URLDecoder.decode(query.substring("state=".length()),StandardCharsets.UTF_8);
        return new String(Base64.getUrlDecoder().decode(state.split("\\.")[0]),StandardCharsets.UTF_8).split(":",-1)[4];
    }
}
