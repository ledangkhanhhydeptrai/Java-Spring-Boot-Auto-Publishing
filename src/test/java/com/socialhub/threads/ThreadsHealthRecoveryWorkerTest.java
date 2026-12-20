package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ThreadsHealthRecoveryWorkerTest {
    private final UUID id = UUID.randomUUID();
    private final OffsetDateTime incident = OffsetDateTime.parse("2026-12-18T10:00:00Z");
    private final OffsetDateTime connected = incident.plusHours(1);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ThreadsPublishingService publishing = mock(ThreadsPublishingService.class);
    private final ThreadsHealthRecoveryWorker worker = new ThreadsHealthRecoveryWorker(db,publishing);

    private void candidate() throws Exception {
        when(db.queryForList(ThreadsHealthRecoveryWorker.CANDIDATES_SQL,UUID.class)).thenReturn(List.of(id));
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("id",UUID.class)).thenReturn(id);
        when(rs.getString("external_account_id")).thenReturn("12345");
        when(rs.getString("access_token_encrypted")).thenReturn("encrypted-test");
        when(rs.getObject("last_connected_at",OffsetDateTime.class)).thenReturn(connected);
        when(rs.getObject("changed_at",OffsetDateTime.class)).thenReturn(incident);
        when(rs.getString("state")).thenReturn("AUTH_INVALID");
        doAnswer(invocation -> {
            RowMapper<?> mapper = invocation.getArgument(1);
            return List.of(mapper.mapRow(rs,0));
        }).when(db).query(eq(ThreadsHealthRecoveryWorker.SNAPSHOT_SQL),any(RowMapper.class),eq(id));
    }

    @Test void verifiedUpdatesOnlyMatchingIncidentAndCredential() throws Exception {
        candidate();
        when(publishing.verifyReauthorizedHealth(id,"12345","encrypted-test"))
            .thenReturn(new ThreadsPublishingService.HealthCheck(ThreadsPublishingService.HealthAccess.VERIFIED,200,null,null));
        worker.checkOne(0L);
        verify(db).update(ThreadsHealthRecoveryWorker.RECOVER_SQL,id,"12345","encrypted-test",connected,incident,"AUTH_INVALID");
        worker.checkOne(Duration.ofMinutes(1).toNanos());
        verify(publishing,times(1)).verifyReauthorizedHealth(id,"12345","encrypted-test");
    }

    @Test void unverifiedNeverClearsAlert() throws Exception {
        candidate();
        when(publishing.verifyReauthorizedHealth(id,"12345","encrypted-test"))
            .thenReturn(ThreadsPublishingService.HealthCheck.unavailable());
        worker.checkOne(0L);
        verify(db,never()).update(eq(ThreadsHealthRecoveryWorker.RECOVER_SQL),any(Object[].class));
    }

    @Test void rateLimitStopsOtherChecksDuringBackoff() throws Exception {
        candidate();
        when(publishing.verifyReauthorizedHealth(id,"12345","encrypted-test"))
            .thenReturn(new ThreadsPublishingService.HealthCheck(ThreadsPublishingService.HealthAccess.RATE_LIMITED,429,null,null));
        worker.checkOne(0L);
        worker.checkOne(Duration.ofMinutes(1).toNanos());
        verify(db,times(1)).queryForList(ThreadsHealthRecoveryWorker.CANDIDATES_SQL,UUID.class);
        verify(db,never()).update(eq(ThreadsHealthRecoveryWorker.RECOVER_SQL),any(Object[].class));
    }

    @Test void rejectedNewCredentialCreatesNewIncidentWithoutClearingOldHold() throws Exception {
        candidate();
        when(publishing.verifyReauthorizedHealth(id,"12345","encrypted-test"))
            .thenReturn(new ThreadsPublishingService.HealthCheck(ThreadsPublishingService.HealthAccess.AUTH_REJECTED,401,"190","0"));
        worker.checkOne(0L);
        verify(db).update(ThreadsHealthRecoveryWorker.REJECT_SQL,id,"12345","encrypted-test",connected,
            "AUTH_INVALID",401,"190","0",incident,"AUTH_INVALID");
        verify(db,never()).update(eq(ThreadsHealthRecoveryWorker.RECOVER_SQL),any(Object[].class));
    }

    @Test void noReauthorizationMeansNoProviderRequest() {
        when(db.queryForList(ThreadsHealthRecoveryWorker.CANDIDATES_SQL,UUID.class)).thenReturn(List.of());
        worker.checkOne(0L);
        verifyNoInteractions(publishing);
    }

    @Test void validProviderQuotaRequiredEvenWhenHttpIs200() throws Exception {
        var json = new ObjectMapper();
        var full = json.readTree("{\"data\":[{\"quota_usage\":100,\"config\":{\"quota_total\":100,\"quota_duration\":86400}}]}");
        assertEquals(ThreadsPublishingService.HealthAccess.VERIFIED,ThreadsPublishingService.healthAccess(200,full));
        assertFalse(ThreadsPublishingService.companyQuotaHasRoom(full));
        assertEquals(ThreadsPublishingService.HealthAccess.AUTH_REJECTED,ThreadsPublishingService.healthAccess(403,full));
        assertEquals(ThreadsPublishingService.HealthAccess.AUTH_REJECTED,ThreadsPublishingService.healthAccess(401,null));
        assertEquals(ThreadsPublishingService.HealthAccess.AUTH_REJECTED,ThreadsPublishingService.healthAccess(400,json.readTree("{\"error\":{\"code\":190}}")));
        assertEquals(ThreadsPublishingService.HealthAccess.UNVERIFIED,ThreadsPublishingService.healthAccess(200,json.readTree("{}")));
        assertEquals(ThreadsPublishingService.HealthAccess.RATE_LIMITED,ThreadsPublishingService.healthAccess(429,null));
        assertEquals(ThreadsPublishingService.HealthAccess.RATE_LIMITED,ThreadsPublishingService.healthAccess(400,json.readTree("{\"error\":{\"code\":4}}")));
        assertEquals(ThreadsPublishingService.HealthAccess.AUTH_REJECTED,ThreadsPublishingService.healthAccess(400,json.readTree("{\"error\":{\"code\":1,\"error_subcode\":2207051}}")));
    }
}
