package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;
import java.time.OffsetDateTime;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ThreadsAccountHealthTest {
    @Test void rejectsAuthButNeverClaimsSuspension() {
        assertEquals("AUTH_INVALID",ThreadsAccountHealth.classify(401,"190"));
        assertEquals("AUTH_INVALID",ThreadsAccountHealth.classify(400,"190"));
        assertEquals("ACCESS_DENIED",ThreadsAccountHealth.classify(403,"200"));
        assertNull(ThreadsAccountHealth.classify(429,"4"));
        assertNull(ThreadsAccountHealth.classify(503,"0"));
    }
    @Test void permalinkAuthErrorsStopGetRetriesButTemporaryErrorsDoNot() {
        assertTrue(ThreadsPublishingService.permalinkAuthRejected(new ThreadsPublishingService.ThreadsApiException("permalink GET",401,null,null)));
        assertTrue(ThreadsPublishingService.permalinkAuthRejected(new ThreadsPublishingService.ThreadsApiException("permalink GET",403,null,null)));
        assertTrue(ThreadsPublishingService.permalinkAuthRejected(new ThreadsPublishingService.ThreadsApiException("permalink GET",400,"190",null)));
        assertFalse(ThreadsPublishingService.permalinkAuthRejected(new ThreadsPublishingService.ThreadsApiException("permalink GET",429,"4",null)));
        assertFalse(ThreadsPublishingService.permalinkAuthRejected(new IllegalStateException("invalid permalink")));
    }
    @Test void temporaryErrorsDoNotCreateAuthAlert() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        ThreadsAccountHealth.rejected(db,UUID.randomUUID(),OffsetDateTime.now(),"encrypted-test",429,"4","0");
        verifyNoInteractions(db);
    }
    @Test void storageFailureNeverChangesPublishingDecision() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        when(db.update(anyString(),any(Object[].class))).thenThrow(new IllegalStateException("test"));
        UUID id=UUID.randomUUID();
        assertDoesNotThrow(()->ThreadsAccountHealth.rejected(db,id,OffsetDateTime.now(),"encrypted-test",401,"190","0"));
    }
    @Test void rejectionIsScopedToExactCredentialAndSanitizesDiagnostics() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        UUID id=UUID.randomUUID();
        OffsetDateTime connection=OffsetDateTime.now();
        ThreadsAccountHealth.rejected(db,id,connection,"encrypted-test",400,"190","invalid-nonnumeric");
        verify(db).update(ThreadsAccountHealth.REJECT_SQL,"AUTH_INVALID",400,"190",null,
            id,connection,"encrypted-test",connection);
        assertTrue(ThreadsAccountHealth.REJECT_SQL.contains("FOR UPDATE"));
    }
    @Test void validFullQuotaIsNotAuthFailureAndStillBlocksPublish() throws Exception {
        var data=new ObjectMapper().readTree("{\"data\":[{\"quota_usage\":100,\"config\":{\"quota_total\":100,\"quota_duration\":86400}}]}");
        assertTrue(ThreadsPublishingService.companyQuotaResponseValid(data));
        assertFalse(ThreadsPublishingService.companyQuotaHasRoom(data));
        assertFalse(ThreadsPublishingService.companyQuotaResponseValid(new ObjectMapper().readTree("{}")));
    }
}
