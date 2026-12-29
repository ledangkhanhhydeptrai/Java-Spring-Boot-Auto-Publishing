package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.socialaccount.entity.SocialAccount;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.*;
import java.util.List;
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
        SocialAccount a=new SocialAccount(); a.threadsOauthAppId=issuer; return a;
    }
    private void enabled(){ReflectionTestUtils.setField(health,"enabled",true);}
    private static ThreadsReplyGrant.Verification v(ThreadsReplyGrant.Outcome outcome,int http,int code,int subcode){
        return new ThreadsReplyGrant.Verification(outcome,http,code,subcode);
    }

    @Test void featureOffPreservesExistingAdmission() {
        assertTrue(health.allows(account(null)));
        assertEquals("",health.claimGate().sql());
        verifyNoInteractions(db);
    }
    @Test void technicalFailureHoldsOnlyItsIssuerAndNeverChangesAccount() {
        enabled();
        var old=account("456");
        health.observe("123",ThreadsAppAvailability.State.HEALTHY);
        health.observe("456",ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE);
        assertTrue(health.allows(account("123")));
        assertFalse(health.allows(old));
        assertFalse(health.allows(account(null)));
        assertEquals("456",old.threadsOauthAppId);
        assertArrayEquals(new Object[]{"456","123"},health.claimGate().args());
        assertTrue(health.claimGate().sql().contains("IN (?)"));
        health.observe("456",ThreadsAppAvailability.State.HEALTHY);
        assertTrue(health.allows(old));
        assertTrue(health.allows(account(null)));
        verifyNoInteractions(db);
    }
    @Test void unknownAndStaleDoNotPermitNewClaims() {
        enabled();
        assertEquals(ThreadsAppAvailability.State.UNKNOWN,health.status("123").state());
        assertEquals(" AND FALSE ",health.claimGate().sql());
        health.observe("123",ThreadsAppAvailability.State.HEALTHY);
        clock.now=clock.now.plusSeconds(901);
        assertEquals(ThreadsAppAvailability.State.STALE,health.status("123").state());
        assertFalse(health.allows(account("123")));
        assertFalse(health.allows(account("999")));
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
}
