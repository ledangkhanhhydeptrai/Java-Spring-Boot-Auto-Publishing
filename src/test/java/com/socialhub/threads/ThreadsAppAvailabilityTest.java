package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.socialaccount.entity.SocialAccount;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.*;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsAppAvailabilityTest {
    private final ThreadsAppRegistry apps=new ThreadsAppRegistry("123","one","456","two","456");
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final MutableClock clock=new MutableClock();
    private final ThreadsAppAvailability health=new ThreadsAppAvailability(apps,db,new ObjectMapper(),mock(ThreadsEgressRoutes.class),clock);

    private static class MutableClock extends Clock {
        Instant now=Instant.parse("2026-12-29T00:00:00Z");
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return now;}
    }
    private SocialAccount account(String issuer) {
        SocialAccount a=new SocialAccount();
        a.id=UUID.randomUUID(); a.threadsOauthAppId=issuer; a.platform="THREADS";
        a.status="CONNECTED"; a.externalAccountId="777";
        a.accessTokenEncrypted="fixture-ciphertext-"+a.id;
        a.tokenExpiresAt=OffsetDateTime.ofInstant(clock.now.plusSeconds(7200),ZoneOffset.UTC);
        a.threadsOauthGrantStartedAt=issuer==null?null:OffsetDateTime.ofInstant(clock.now,ZoneOffset.UTC);
        return a;
    }
    private ThreadsAppAvailability.Sample sample(SocialAccount a) {
        return new ThreadsAppAvailability.Sample(a.id,a.threadsOauthAppId,a.externalAccountId,
                a.accessTokenEncrypted,a.tokenExpiresAt,a.threadsOauthGrantStartedAt);
    }
    private void enabled(){ReflectionTestUtils.setField(health,"enabled",true);}
    private static ThreadsReplyGrant.Verification v(ThreadsReplyGrant.Outcome outcome,int http,int code,int subcode){
        return new ThreadsReplyGrant.Verification(outcome,http,code,subcode);
    }
    private void verified(SocialAccount a,String appId) {
        health.recordProbe(appId,sample(a),v(ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1));
        health.observe(appId,ThreadsAppAvailability.State.HEALTHY);
    }

    @Test void featureOffFailsClosed() {
        assertFalse(health.allows(account(null)));
        assertEquals(" AND FALSE ",health.claimGate().sql());
        verifyNoInteractions(db);
    }
    @Test void legacyUsesOnlyConfiguredIssuerAndDoesNotBackfillOrAuthorizeOtherAccounts() {
        enabled();
        var legacy=account(null);
        var otherLegacy=account(null);
        verified(legacy,"123"); // wrong issuer; even a success is rejected
        assertFalse(health.allows(legacy));
        verified(legacy,"456");
        assertFalse(health.allows(legacy));
        assertFalse(health.allows(otherLegacy));
        assertFalse(health.allows(account("456")));
        assertNull(legacy.threadsOauthAppId);
        assertNull(legacy.threadsOauthGrantStartedAt);
        assertEquals(" AND FALSE ",health.claimGate().sql());
        var proven=account("456");
        verified(proven,"456");
        var gate=health.claimGate();
        assertTrue(gate.matches(proven));
        assertFalse(gate.matches(legacy));
        assertFalse(gate.matches(otherLegacy));
        assertTrue(gate.sql().contains("IS NOT DISTINCT FROM v.issuer"));
        assertTrue(gate.sql().contains("sha256"));
        assertTrue(gate.sql().contains("threads_privacy_requests"));
        assertTrue(gate.sql().contains("threads_account_health_alerts"));
        assertTrue(gate.sql().contains("a.threads_oauth_grant_started_at IS NULL"));
        assertEquals(proven.id,gate.args()[0]);
        assertEquals("456",gate.args()[1]);
        assertEquals("456",gate.args()[4]);
        assertEquals(8,gate.args().length);
        assertNotEquals(legacy.accessTokenEncrypted,gate.args()[3]);
        verifyNoInteractions(db);
    }
    @Test void credentialOrIdentityChangeInvalidatesProofIncludingAlreadyAdmittedSnapshot() {
        enabled();
        var legacy=account("456");
        verified(legacy,"456");
        var gate=health.claimGate();
        legacy.accessTokenEncrypted="new-ciphertext";
        assertFalse(health.allows(legacy));
        assertFalse(gate.matches(legacy));
        verified(legacy,"456");
        assertTrue(health.allows(legacy));
        legacy.externalAccountId="888";
        assertFalse(health.allows(legacy));
        legacy.externalAccountId="777";
        legacy.threadsOauthAppId="123";
        assertFalse(health.allows(legacy));
    }
    @Test void appRateLimitClearsOnlyItsOwnProofsAndRequiresNewVerificationAfterCooldown() {
        enabled();
        var primary=account("123");
        var old=account("456");
        verified(primary,"123");
        verified(old,"456");
        health.recordProbe("456",sample(old),v(ThreadsReplyGrant.Outcome.RATE_LIMITED,429,4,0));
        assertEquals(ThreadsAppAvailability.State.RATE_LIMITED,health.status(null).state());
        assertTrue(health.allows(primary));
        assertFalse(health.allows(old));
        verified(old,"456");
        assertFalse(health.allows(old));
        clock.now=clock.now.plusSeconds(901);
        assertFalse(health.allows(old));
        verified(old,"456");
        assertTrue(health.allows(old));
    }
    @Test void technicalAndPolicyFailureHoldOnlyAffectedGrantWithoutReassignment() {
        enabled();
        var a=account("456");
        var b=account("456");
        verified(a,"456");
        verified(b,"456");
        health.recordProbe("456",sample(a),v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,-1,-1));
        assertFalse(health.allows(a));
        assertTrue(health.allows(b));
        health.recordProbe("456",sample(b),v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,1,2207051));
        assertEquals(ThreadsAppAvailability.State.CHECK_REQUIRED,health.grantStatus(b).state());
        assertFalse(health.allows(b));
        verified(b,"456");
        assertFalse(health.allows(b)); // A valid debugger response alone cannot clear policy hold.
        assertEquals(" AND FALSE ",health.claimGate().sql());
        assertEquals("456",a.threadsOauthAppId);
        assertEquals("456",b.threadsOauthAppId);
    }
    @Test void eligibilityRequiresExactGrantAndDatabaseAdmission() {
        var a = account("123");
        UUID workspace = UUID.randomUUID();

        class AdmissionDb extends JdbcTemplate {
            boolean permitted = true;

            private String currentDigest() {
                try {
                    return java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256")
                            .digest(a.accessTokenEncrypted.getBytes(
                                java.nio.charset.StandardCharsets.UTF_8)));
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new AssertionError(e);
                }
            }

            private boolean matchesGrant(Object[] args, int offset) {
                return java.util.Objects.equals(a.id, args[offset])
                    && java.util.Objects.equals(a.threadsOauthAppId, args[offset + 1])
                    && java.util.Objects.equals(a.externalAccountId, args[offset + 2])
                    && java.util.Objects.equals(currentDigest(), args[offset + 3])
                    && java.util.Objects.equals(a.threadsOauthAppId, args[offset + 4])
                    && java.util.Objects.equals(a.tokenExpiresAt, args[offset + 5])
                    && java.util.Objects.equals(a.threadsOauthGrantStartedAt, args[offset + 6])
                    && args[offset + 7] instanceof OffsetDateTime validUntil
                    && validUntil.toInstant().isAfter(clock.now);
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> type, Object... args) {
                assertTrue(sql.contains("encode(sha256(convert_to(a.access_token_encrypted,'UTF8')),'hex')=v.token_digest"));
                assertTrue(sql.contains("threads_privacy_requests"));
                assertTrue(sql.contains("threads_account_health_alerts"));

                boolean allowed;

                if (sql.contains("a.workspace_id=?")) {
                    assertEquals(10, args.length);

                    allowed = permitted
                        && a.id.equals(args[0])
                        && workspace.equals(args[1])
                        && matchesGrant(args, 2);
                } else {
                    assertEquals(17, args.length);

                    allowed = permitted
                        && a.id.equals(args[0])
                        && matchesGrant(args, 1)
                        && matchesGrant(args, 9);
                }

                return type.cast(allowed);
            }
        }

        var admissionDb = new AdmissionDb();

        var worker = new ThreadsAppAvailability(
            apps, admissionDb, new ObjectMapper(),
            mock(ThreadsEgressRoutes.class), clock);

        ReflectionTestUtils.setField(worker, "enabled", true);

        assertFalse(worker.eligibleForAllocation(workspace, a.id));

        worker.recordProbe("123", sample(a),
            v(ThreadsReplyGrant.Outcome.VERIFIED, 200, -1, -1));

        worker.observe("123", ThreadsAppAvailability.State.HEALTHY);

        var claim = worker.claimGate();

        assertTrue(worker.eligibility(workspace, a).eligible());
        assertTrue(worker.stillAllowed(a.id, claim));

        admissionDb.permitted = false;

        assertEquals("ACCOUNT_HELD",
            worker.eligibility(workspace, a).reason());

        assertFalse(worker.stillAllowed(a.id, claim));

        admissionDb.permitted = true;
        a.accessTokenEncrypted = "new-token";

        assertFalse(worker.eligibleForAllocation(workspace, a.id));
        assertFalse(worker.eligibility(workspace, a).eligible());
        assertFalse(worker.stillAllowed(a.id, claim));
        assertFalse(claim.matches(a));

        worker.recordProbe("123", sample(a),
            v(ThreadsReplyGrant.Outcome.VERIFIED, 200, -1, -1));

        assertTrue(worker.eligibleForAllocation(workspace, a.id));
        assertTrue(worker.eligibility(workspace, a).eligible());
        assertFalse(worker.stillAllowed(a.id, claim));
        assertTrue(worker.stillAllowed(a.id, worker.claimGate()));
    }

    @Test void unknownAndStaleDoNotPermitNewClaims() {
        enabled();
        var a=account("123");
        assertEquals(ThreadsAppAvailability.State.UNKNOWN,health.status("123").state());
        assertEquals(" AND FALSE ",health.claimGate().sql());
        verified(a,"123");
        clock.now=clock.now.plusSeconds(901);
        assertEquals(ThreadsAppAvailability.State.STALE,health.status("123").state());
        assertFalse(health.allows(a));
        assertFalse(health.allows(account("999")));
        assertEquals(" AND FALSE ",health.claimGate().sql());
    }
    @Test void probeQueriesLegacyOnlyOnItsConfiguredAppAndReportsNoGrant() {
        enabled();
        when(db.query(eq(ThreadsAppAvailability.SAMPLE_SQL),any(RowMapper.class),eq("123"),eq(false),eq("123"))).thenReturn(List.of());
        when(db.query(eq(ThreadsAppAvailability.SAMPLE_SQL),any(RowMapper.class),eq("456"),eq(true),eq("456"))).thenReturn(List.of());
        health.probe(apps.byId("123").orElseThrow());
        health.probe(apps.byId("456").orElseThrow());
        verify(db).query(eq(ThreadsAppAvailability.SAMPLE_SQL),any(RowMapper.class),eq("123"),eq(false),eq("123"));
        verify(db).query(eq(ThreadsAppAvailability.SAMPLE_SQL),any(RowMapper.class),eq("456"),eq(true),eq("456"));
        assertEquals(ThreadsAppAvailability.State.NO_VERIFIED_GRANT,health.status(null).state());
        assertTrue(ThreadsAppAvailability.SAMPLE_SQL.contains("a.threads_oauth_app_id IS NULL AND ?"));
        assertTrue(ThreadsAppAvailability.SAMPLE_SQL.contains("a.threads_oauth_grant_started_at IS NULL"));
    }
    @Test void technicalVsPolicyRateAndUnknownClassification() {
        var temporary=v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,-1,-1);
        var policy=v(ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,503,1,2207051);
        assertEquals(ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE,ThreadsAppAvailability.classify(List.of(temporary)));
        assertEquals(ThreadsAppAvailability.State.CHECK_REQUIRED,ThreadsAppAvailability.classify(List.of(policy)));
        assertEquals(ThreadsAppAvailability.State.CHECK_REQUIRED,ThreadsAppAvailability.classify(List.of(temporary,v(ThreadsReplyGrant.Outcome.INVALID_TOKEN,401,190,0))));
        assertEquals(ThreadsAppAvailability.State.RATE_LIMITED,ThreadsAppAvailability.classify(List.of(v(ThreadsReplyGrant.Outcome.RATE_LIMITED,429,4,0))));
        assertEquals(ThreadsAppAvailability.State.HEALTHY,ThreadsAppAvailability.classify(List.of(temporary,v(ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1))));
        assertEquals(ThreadsAppAvailability.State.NO_VERIFIED_GRANT,ThreadsAppAvailability.classify(List.of()));
    }

    @Test void reconnectPlanIsReadOnlyAndNeverApprovesCrossAppMigration() {
        enabled();
        var old=account(null);
        var primary=account("123");
        health.recordProbe("456",sample(old),v(ThreadsReplyGrant.Outcome.PROVIDER_REJECTED,400,200,5258006));
        var access=mock(com.socialhub.security.AccessService.class);
        var accounts=mock(com.socialhub.socialaccount.repository.SocialAccountRepository.class);
        UUID workspace=UUID.randomUUID();
        when(accounts.findByWorkspaceIdAndPlatform(workspace,"THREADS")).thenReturn(List.of(old,primary));
        var controller=new ThreadsAppAvailabilityController(access,accounts,apps,health);
        var plans=controller.reconnectPlan(workspace,"primary");
        assertEquals("CROSS_APP_IDENTITY_REVIEW_REQUIRED",plans.getFirst().decision());
        assertEquals("456",plans.getFirst().sourceAppId());
        assertFalse(plans.getFirst().sourceIssuerProven());
        assertEquals("123",plans.getFirst().targetAppId());
        assertEquals("PROVIDER_REJECTED",plans.getFirst().grantOutcome());
        assertEquals(5258006,plans.getFirst().providerSubcode());
        assertFalse(plans.getFirst().crossAppIdentityVerified());
        assertFalse(plans.getFirst().automaticSwitchAllowed());
        assertEquals("SAME_APP_REAUTHORIZATION",plans.getLast().decision());
        assertFalse(plans.getLast().automaticSwitchAllowed());
        verify(access).admin(workspace);
        verify(accounts).findByWorkspaceIdAndPlatform(workspace,"THREADS");
        verifyNoMoreInteractions(accounts);
        verifyNoInteractions(db);
        old.accessTokenEncrypted="replaced";
        assertNull(health.grantDiagnostic(old));
    }
}
