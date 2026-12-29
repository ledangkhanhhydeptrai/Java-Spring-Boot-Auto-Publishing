package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ThreadsPrivacyServiceTest {
    private static final String BASE = "https://example.test/api/threads/oauth/data-deletion/status/";
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private ThreadsPrivacyService service(boolean enabled) {
        return new ThreadsPrivacyService(db,ThreadsPrivacySignatureTest.JSON,
                new ThreadsAppRegistry("123", ThreadsPrivacySignatureTest.SECRET, "456", "second-secret", "123"),
                "https://example.test/api/threads/oauth/callback",enabled);
    }

    @Test void disabledAndInvalidRequestsNeverTouchDatabase() {
        var disabled=assertThrows(ResponseStatusException.class,
                ()->service(false).receive(ThreadsPrivacyService.Kind.DEAUTHORIZE,"bad"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,disabled.getStatusCode());
        var invalid=assertThrows(ResponseStatusException.class,
                ()->service(true).receive(ThreadsPrivacyService.Kind.DATA_DELETION,"bad"));
        assertEquals(HttpStatus.BAD_REQUEST,invalid.getStatusCode());
        verifyNoInteractions(db);
    }

    @Test void unknownStatusDoesNotExposeAccountInformation() {
        var missing=assertThrows(ResponseStatusException.class,()->service(true).deletionStatus(UUID.randomUUID()));
        assertEquals(HttpStatus.NOT_FOUND,missing.getStatusCode());
    }

    @Test void statusReflectsStoredDeletionLifecycleOnly() {
        UUID code=UUID.randomUUID();
        when(db.queryForList(contains("event_kind='DATA_DELETION'"),eq(String.class),eq(code)))
                .thenReturn(List.of("REVIEW_REQUIRED"), List.of("PROCESSING"), List.of("COMPLETED"),
                        List.of("TOKEN_REVOKED"));
        assertEquals("PENDING_MANUAL_REVIEW",service(true).deletionStatus(code));
        assertEquals("PROCESSING",service(true).deletionStatus(code));
        assertEquals("COMPLETED",service(true).deletionStatus(code));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,assertThrows(ResponseStatusException.class,
                ()->service(true).deletionStatus(code)).getStatusCode());
    }

    @Test void controllerReportsActualStateWithoutSubjectOrTicket() {
        ThreadsPrivacyService privacy=mock(ThreadsPrivacyService.class);
        UUID code=UUID.randomUUID();
        when(privacy.deletionStatus(code)).thenReturn("PENDING_MANUAL_REVIEW","PROCESSING","COMPLETED");
        var controller=new ThreadsPrivacyController(privacy);
        var pending=controller.status(code);
        assertEquals(HttpStatus.OK,pending.getStatusCode());
        assertEquals("no-store",pending.getHeaders().getCacheControl());
        assertTrue(pending.getBody().contains("PENDING_MANUAL_REVIEW"));
        assertTrue(controller.status(code).getBody().contains("not yet confirmed complete"));
        String completed=controller.status(code).getBody();
        assertTrue(completed.contains("COMPLETED"));
        assertFalse(completed.contains("not yet confirmed complete"));
        assertFalse(completed.contains(code.toString()));
    }

    private static String validRequest() throws Exception {
        return ThreadsPrivacySignatureTest.signed(
                "{\"algorithm\":\"HMAC-SHA256\",\"app_id\":\"123\",\"user_id\":\"12345\",\"issued_at\":"
                +Instant.now().getEpochSecond()+"}", ThreadsPrivacySignatureTest.SECRET);
    }

    @Test void secondaryCallbackNeverRevokesPrimaryGrant() throws Exception {
        String signed = ThreadsPrivacySignatureTest.signed(
                "{\"algorithm\":\"HMAC-SHA256\",\"user_id\":\"12345\",\"issued_at\":" +
                        Instant.now().getEpochSecond() + "}", "second-secret");
        service(true).receive(ThreadsPrivacyService.Kind.DATA_DELETION, signed);
        verify(db).update(contains("threads_oauth_app_id=? AND external_account_id=?"),
                eq("456"),eq("12345"),eq("DATA_DELETION"),any(OffsetDateTime.class));
        verify(db,never()).update(contains("threads_oauth_app_id=? AND external_account_id=?"),
                eq("123"),anyString(),anyString(),any(OffsetDateTime.class));
    }

    @Test void validDataDeletionRevokesOnlyProvenGrantAndCreatesPendingReceipt() throws Exception {
        var service=service(true);
        var receipt=service.receive(ThreadsPrivacyService.Kind.DATA_DELETION,validRequest());
        assertEquals(BASE+receipt.code(),receipt.url());
        verify(db).update(contains("threads_oauth_app_id=? AND external_account_id=?"),
                eq("123"),eq("12345"),eq("DATA_DELETION"),any(OffsetDateTime.class));
        verify(db).update(contains("INSERT INTO threads_privacy_requests"),eq(receipt.code()),
                eq("123"),eq("12345"),eq("DATA_DELETION"),anyString(),any(OffsetDateTime.class),
                eq("REVIEW_REQUIRED"),eq(0));
        verify(db,never()).update(startsWith("DELETE"),any(Object[].class));
    }


    @Test void deauthorizationWithProvenGrantIsNotADeletionCompletion() throws Exception {
        when(db.update(contains("threads_oauth_app_id=? AND external_account_id=?"),
                eq("123"),eq("12345"),eq("DEAUTHORIZE"),any(OffsetDateTime.class))).thenReturn(1);
        when(db.queryForObject(contains("threads_oauth_app_id IS NULL"),eq(Boolean.class),eq("12345")))
                .thenReturn(false);
        var receipt=service(true).receive(ThreadsPrivacyService.Kind.DEAUTHORIZE,validRequest());
        verify(db).update(contains("INSERT INTO threads_privacy_requests"),eq(receipt.code()),
                eq("123"),eq("12345"),eq("DEAUTHORIZE"),anyString(),any(OffsetDateTime.class),
                eq("TOKEN_REVOKED"),eq(1));
    }

    @Test void duplicateCallbackReturnsOriginalReceiptWithoutAnyWrites() throws Exception {
        UUID original=UUID.randomUUID();
        when(db.query(contains("SELECT confirmation_code"),org.mockito.ArgumentMatchers.<RowMapper<Object>>any(),
                eq("123"),eq("DATA_DELETION"),anyString())).thenAnswer(invocation -> {
            RowMapper<Object> mapper=invocation.getArgument(1);
            ResultSet rs=mock(ResultSet.class);
            when(rs.getObject(1,UUID.class)).thenReturn(original);
            return List.of(mapper.mapRow(rs,0));
        });
        var receipt=service(true).receive(ThreadsPrivacyService.Kind.DATA_DELETION,validRequest());
        assertEquals(original,receipt.code());
        assertEquals(BASE+original,receipt.url());
        verify(db,never()).update(anyString(),any(Object[].class));
    }
}
