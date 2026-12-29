package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import java.net.http.HttpClient;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Optional;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ThreadsAnalyticsServiceTest {
    private final UUID workspace=UUID.randomUUID(), source=UUID.randomUUID(), accountId=UUID.randomUUID();
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final SocialAccountRepository accounts=mock(SocialAccountRepository.class);
    private final ThreadsAppRegistry apps=new ThreadsAppRegistry("123","primary-secret","456","secondary-secret","456","456");
    private final ThreadsAppAvailability availability=mock(ThreadsAppAvailability.class);
    private final ThreadsEgressRoutes routes=mock(ThreadsEgressRoutes.class);
    private final ThreadsAnalyticsClient client=mock(ThreadsAnalyticsClient.class);
    private final ThreadsAnalyticsService service=new ThreadsAnalyticsService(db,accounts,apps,availability,routes,client,
            Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"),ZoneOffset.UTC));
    private final SocialAccount a=new SocialAccount();

    @BeforeEach void setup() {
        a.id=accountId; a.threadsOauthAppId="456"; a.platform="THREADS"; a.displayName="fixture";
        a.externalAccountId="789";
        when(db.query(contains("WHERE workspace_id=? AND id=?"),org.mockito.ArgumentMatchers.<RowMapper<ThreadsAnalyticsService.Source>>any(),eq(workspace),eq(source)))
                .thenReturn(List.of(new ThreadsAnalyticsService.Source(source,"Brand","Tab")));
        when(db.query(contains("COUNT(*) OVER"),org.mockito.ArgumentMatchers.<RowMapper<ThreadsAnalyticsService.Candidate>>any(),
                eq(workspace),eq(source),eq(ThreadsAnalyticsService.CANDIDATE_CAP)))
                .thenReturn(List.of(new ThreadsAnalyticsService.Candidate(UUID.randomUUID(),2,accountId,"1234",null,null,1)));
        when(accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")).thenReturn(List.of(a));
        when(availability.eligibility(workspace,a)).thenReturn(new ThreadsAppAvailability.Eligibility("456","Old",true,false,"APP_QUARANTINED",false));
    }

    @Test void disabledRefreshNeverReadsCredentialsOrCallsMeta() {
        var result=service.refresh(workspace,source);
        assertEquals("ANALYTICS_DISABLED",result.state());
        verifyNoInteractions(accounts,client,routes,availability);
    }

    @Test void evenEnabledRefreshNeverCallsMetaForQuarantinedIssuer() {
        ReflectionTestUtils.setField(service,"enabled",true);
        var r=service.refresh(workspace,source);
        assertEquals(0,r.attempted());
        assertEquals("NO_PENDING_ELIGIBLE_ROWS",r.state());
        verifyNoInteractions(client,routes);
        assertEquals("REFRESH_COOLDOWN",service.refresh(workspace,source).state());
    }

    @Test void rankShowsBlockedRatherThanZeroAndDoesNotCallMeta() {
        ReflectionTestUtils.setField(service,"enabled",true);
        var r=service.ranking(workspace,source,ThreadsAnalyticsMetrics.Sort.ENGAGEMENT,0,50);
        assertEquals(1,r.totalPublishedJobs());
        assertEquals(1,r.blockedJobs());
        assertEquals(0,r.rankedJobs());
        assertNull(r.rows().getFirst().score());
        assertNull(r.rows().getFirst().rank());
        assertEquals("APP_QUARANTINED",r.rows().getFirst().state());
        verifyNoInteractions(client,routes);
    }

    @Test void differentWorkspaceCannotRefreshOrRank() {
        UUID other=UUID.randomUUID();
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(ApiException.class,()->service.refresh(other,source)).status);
        assertEquals(HttpStatus.NOT_FOUND,assertThrows(ApiException.class,()->service.ranking(other,source,ThreadsAnalyticsMetrics.Sort.LIKES,0,50)).status);
        verifyNoInteractions(client,routes,accounts);
    }

    @Test void eligibleRowsUseExactAccountAndRankCachedResultsWithoutAnotherCall() throws Exception {
        ReflectionTestUtils.setField(service,"enabled",true);
        byte[] key=new byte[32],iv=new byte[12];
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));
        byte[] encrypted=cipher.doFinal("fixture-token".getBytes(StandardCharsets.UTF_8));
        byte[] packed=new byte[12+encrypted.length];
        System.arraycopy(encrypted,0,packed,12,encrypted.length);
        a.accessTokenEncrypted="aesgcm:v1:"+Base64.getEncoder().encodeToString(packed);
        ReflectionTestUtils.setField(service,"tokenKey",Base64.getEncoder().encodeToString(key));
        a.threadsOauthAppId="123";
        a.threadsOauthGrantStartedAt=OffsetDateTime.parse("2026-12-01T00:00:00Z");
        when(availability.eligibility(workspace,a)).thenReturn(new ThreadsAppAvailability.Eligibility("123","Primary",true,true,"ELIGIBLE",true));
        var job1=UUID.randomUUID(); var job2=UUID.randomUUID();
        when(db.query(contains("COUNT(*) OVER"),org.mockito.ArgumentMatchers.<RowMapper<ThreadsAnalyticsService.Candidate>>any(),
                eq(workspace),eq(source),eq(ThreadsAnalyticsService.CANDIDATE_CAP))).thenReturn(List.of(
                new ThreadsAnalyticsService.Candidate(job1,2,accountId,"100",null,null,2),
                new ThreadsAnalyticsService.Candidate(job2,3,accountId,"101",null,null,2)));
        when(accounts.findByIdAndWorkspaceIdAndPlatform(accountId,workspace,"THREADS")).thenReturn(Optional.of(a));
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1"),eq(Boolean.class),eq(workspace),eq(source),eq(job1),eq(accountId),eq("100"))).thenReturn(true);
        when(db.queryForObject(contains("SELECT EXISTS(SELECT 1"),eq(Boolean.class),eq(workspace),eq(source),eq(job2),eq(accountId),eq("101"))).thenReturn(true);
        HttpClient http=mock(HttpClient.class);
        when(routes.forAccount(accountId)).thenReturn(http);
        when(client.verify(eq(http),eq(apps.byId("123").orElseThrow()),eq(a.externalAccountId),eq("fixture-token")))
                .thenReturn(new ThreadsAnalyticsClient.Verification(ThreadsAnalyticsClient.State.OK,0));
        when(client.read(http,"100","fixture-token")).thenReturn(new ThreadsAnalyticsClient.Result(ThreadsAnalyticsClient.State.OK,
                new ThreadsAnalyticsMetrics.Metrics(null,7L,2L,1L,0L,null)));
        when(client.read(http,"101","fixture-token")).thenReturn(new ThreadsAnalyticsClient.Result(ThreadsAnalyticsClient.State.OK,
                new ThreadsAnalyticsMetrics.Metrics(null,20L,2L,1L,0L,null)));
        assertEquals(2,service.refresh(workspace,source).successful());
        var ranked=service.ranking(workspace,source,ThreadsAnalyticsMetrics.Sort.ENGAGEMENT,0,50);
        assertEquals(2,ranked.rankedJobs());
        assertEquals(3,ranked.rows().getFirst().sheetRow());
        assertEquals(23L,ranked.rows().getFirst().score());
        assertEquals(0,service.ranking(workspace,source,ThreadsAnalyticsMetrics.Sort.SHARES,0,50).rankedJobs());
        verify(client,times(2)).verify(eq(http),eq(apps.byId("123").orElseThrow()),eq(a.externalAccountId),eq("fixture-token"));
        verify(client).read(http,"100","fixture-token");
        verify(client).read(http,"101","fixture-token");
        verifyNoMoreInteractions(client);
        // Old issuer remains quarantined even if the mocked health response is still eligible.
        a.threadsOauthAppId="456";
        assertEquals(0,service.ranking(workspace,source,ThreadsAnalyticsMetrics.Sort.ENGAGEMENT,0,50).rankedJobs());
    }

    @Test void controllerChecksAdminBeforeAccessingData() {
        AccessService access=mock(AccessService.class);
        ThreadsAnalyticsService downstream=mock(ThreadsAnalyticsService.class);
        var controller=new ThreadsAnalyticsController(access,downstream);
        doThrow(new ApiException(HttpStatus.FORBIDDEN,"Forbidden")).when(access).admin(workspace);
        assertThrows(ApiException.class,()->controller.sources(workspace));
        assertThrows(ApiException.class,()->controller.ranking(workspace,source,ThreadsAnalyticsMetrics.Sort.LIKES,0,50));
        assertThrows(ApiException.class,()->controller.refresh(workspace,source));
        verifyNoInteractions(downstream);
    }
}
