package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsRestrictionRecoveryServiceTest {

    private JdbcTemplate db;
    private AccessService access;
    private TransactionTemplate tx;
    private ThreadsPublishingService publishing;
    private ThreadsRestrictionRetryGuard retryGuard;
    private ThreadsRestrictionRecoveryService service;

    private UUID workspaceId;
    private UUID accountId;
    private OffsetDateTime incidentAt;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        access = mock(AccessService.class);
        tx = mock(TransactionTemplate.class);
        publishing = mock(ThreadsPublishingService.class);
        retryGuard = mock(ThreadsRestrictionRetryGuard.class);

        service = new ThreadsRestrictionRecoveryService(
                db,
                access,
                tx,
                publishing,
                retryGuard
        );

        workspaceId = UUID.randomUUID();
        accountId = UUID.randomUUID();
        incidentAt = OffsetDateTime.now().minusHours(1);
    }

    @Test
    void rejectsMissingAccount() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        null,
                        incidentAt,
                        true,
                        "123456789"
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsUnconfirmedRecovery() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        false,
                        "123456789"
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsMissingIncident() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        null,
                        true,
                        "123456789"
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsNullEvidence() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        true,
                        null
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsBlankEvidence() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        true,
                        "   "
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsInvalidPostId() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        true,
                        "invalid-post-id"
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsOversizedPostId() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        true,
                        "1".repeat(33)
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsOversizedEvidence() {
        assertThrows(ApiException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        true,
                        "1".repeat(2001)
                )
        );

        assertNoRecoverySideEffects();
    }

    @Test
    void rejectsRecoveryWhenAdminAccessDenied() {
        doThrow(new SecurityException("Access denied"))
                .when(access)
                .admin(workspaceId);

        assertThrows(SecurityException.class, () ->
                service.recover(
                        workspaceId,
                        accountId,
                        incidentAt,
                        true,
                        "123456789"
                )
        );

        assertNoRecoverySideEffects();
    }

    private void assertNoRecoverySideEffects() {
        verifyNoInteractions(
                db,
                tx,
                publishing,
                retryGuard
        );
    }
}