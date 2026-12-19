package com.socialhub.socialaccount.service.implement;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SocialAccountDeletionTest {
    private final UUID workspace = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private SocialAccountRepository repo;
    private AccessService access;
    private SocialAccountServiceImpl service;
    private CompanyThreadsAccountDeletion deletion;

    @BeforeEach
    void setUp() {
        repo = mock(SocialAccountRepository.class);
        access = mock(AccessService.class);
        deletion = mock(CompanyThreadsAccountDeletion.class);
        service = new SocialAccountServiceImpl(repo, access, deletion);
    }

    @Test
    void protectsHistoryAndDoesNotChangeAccountOrCredentials() {
        SocialAccount account = new SocialAccount();
        account.id = id;
        account.platform = "THREADS";
        account.status = "CONNECTED";
        account.accessTokenEncrypted = "test-placeholder";
        when(repo.findForDeletion(workspace, id)).thenReturn(Optional.of(account));
        when(repo.hasPublishingJobs(id)).thenReturn(true);

        doThrow(new ApiException(HttpStatus.CONFLICT, "Unsafe history")).when(deletion).prepare(workspace, id, null);
        ApiException error = assertThrows(ApiException.class, () -> service.delete(workspace, id));
        assertEquals(HttpStatus.CONFLICT, error.status);
        assertEquals("CONNECTED", account.status);
        assertEquals("test-placeholder", account.accessTokenEncrypted);
        InOrder order = inOrder(access, repo);
        order.verify(access).admin(workspace);
        order.verify(repo).findForDeletion(workspace, id);
        order.verify(repo).hasPublishingJobs(id);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void eligibleThreadsHistoryUsesPreparationBeforeDeletion() {
        SocialAccount account = new SocialAccount();
        account.id = id;
        account.platform = "THREADS";
        account.externalAccountId = "123";
        when(repo.findForDeletion(workspace, id)).thenReturn(Optional.of(account));
        when(repo.hasPublishingJobs(id)).thenReturn(true);
        service.delete(workspace, id);
        InOrder order = inOrder(repo, deletion);
        order.verify(repo).findForDeletion(workspace, id);
        order.verify(repo).hasPublishingJobs(id);
        order.verify(deletion).prepare(workspace, id, "123");
        order.verify(repo).delete(account);
        order.verify(repo).flush();
    }

    @Test
    void protectsFacebookPageHistoryAsWell() {
        SocialAccount account = new SocialAccount();
        account.id = id;
        account.platform = "FACEBOOK_PAGE";
        when(repo.findForDeletion(workspace, id)).thenReturn(Optional.of(account));
        when(repo.hasPublishingJobs(id)).thenReturn(true);
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ApiException.class, () -> service.delete(workspace, id)).status);
        verify(repo, never()).delete(any());
    }

    @Test
    void allowsDeletionWithoutJobsAfterScopedLockAndHistoryCheck() {
        SocialAccount account = new SocialAccount();
        account.id = id;
        when(repo.findForDeletion(workspace, id)).thenReturn(Optional.of(account));
        when(repo.hasPublishingJobs(id)).thenReturn(false);
        service.delete(workspace, id);
        InOrder order = inOrder(access, repo);
        order.verify(access).admin(workspace);
        order.verify(repo).findForDeletion(workspace, id);
        order.verify(repo).hasPublishingJobs(id);
        order.verify(repo).delete(account);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void missingOrOtherWorkspaceAccountIsNotDeleted() {
        when(repo.findForDeletion(workspace, id)).thenReturn(Optional.empty());
        assertEquals(HttpStatus.NOT_FOUND,
                assertThrows(ApiException.class, () -> service.delete(workspace, id)).status);
        verify(repo).findForDeletion(workspace, id);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void rejectsUnauthorizedUserBeforeReadingAccount() {
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "Forbidden")).when(access).admin(workspace);
        assertEquals(HttpStatus.FORBIDDEN,
                assertThrows(ApiException.class, () -> service.delete(workspace, id)).status);
        verifyNoInteractions(repo);
    }

    @Test
    void deletionUsesReadCommittedTransaction() throws NoSuchMethodException {
        Transactional annotation = SocialAccountServiceImpl.class
                .getMethod("delete", UUID.class, UUID.class).getAnnotation(Transactional.class);
        assertNotNull(annotation);
        assertEquals(Isolation.READ_COMMITTED, annotation.isolation());
    }
}
