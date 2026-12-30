package com.socialhub.publishingreview.service.implement;

import com.socialhub.common.ApiException;
import com.socialhub.post.entity.Post;
import com.socialhub.publishingjob.entity.PublishingJob;
import com.socialhub.publishingjob.repository.PublishingJobRepository;
import com.socialhub.publishingreview.dto.PublishingReviewDto;
import com.socialhub.publishingreview.entity.PublishingReview;
import com.socialhub.publishingreview.repository.PublishingReviewRepository;
import com.socialhub.security.AccessService;
import com.socialhub.user.entity.User;
import com.socialhub.workspace.entity.Workspace;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Pure Mockito tests: no Spring context, PostgreSQL, scheduler, or Meta HTTP.
 * Checks the existing PublishingReviewServiceImpl authorization/validation paths.
 */
class PublishingReviewSafetyTest {

    private PublishingReviewRepository reviews;
    private PublishingJobRepository jobs;
    private AccessService access;
    private EntityManager entityManager;
    private PublishingReviewServiceImpl service;
    private JdbcTemplate jdbc;
    private com.socialhub.threads.ThreadsPublishingService threadsPublishing;

    private UUID jobId;
    private UUID workspaceId;
    private UUID reviewerId;
    private PublishingJob job;

    @BeforeEach
    void setUp() {
        reviews = mock(PublishingReviewRepository.class);
        jobs = mock(PublishingJobRepository.class);
        access = mock(AccessService.class);
        entityManager = mock(EntityManager.class);
        jdbc = mock(JdbcTemplate.class);
        threadsPublishing = mock(com.socialhub.threads.ThreadsPublishingService.class);
        service = new PublishingReviewServiceImpl(
                reviews,
                jobs,
                access,
                entityManager,
                jdbc,
                threadsPublishing
        );

        jobId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
        reviewerId = UUID.randomUUID();

        Workspace workspace = mock(Workspace.class);
        when(workspace.getId()).thenReturn(workspaceId);
        Post post = new Post();
        post.setId(UUID.randomUUID());
        post.setWorkspace(workspace);
        job = new PublishingJob();
        job.setPost(post);
        job.setStatus("NEEDS_REVIEW");
        job.setAttemptCount(1);
    }

    private void stubJob() {
        when(jobs.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
    }


    private PublishingReviewDto.ConfirmPublished publishedRequest(
            String externalId, String url, String evidence, String note) {
        PublishingReviewDto.ConfirmPublished request = mock(PublishingReviewDto.ConfirmPublished.class);
        when(request.externalPostId()).thenReturn(externalId);
        when(request.evidence()).thenReturn(evidence);
        when(request.publishedUrl()).thenReturn(url);
        when(request.note()).thenReturn(note);
        return request;
    }

    private PublishingReviewDto.ConfirmNotPublished notPublishedRequest(String evidence, String note) {
        PublishingReviewDto.ConfirmNotPublished request = mock(PublishingReviewDto.ConfirmNotPublished.class);
        when(request.evidence()).thenReturn(evidence);
        when(request.note()).thenReturn(note);
        return request;
    }

    @Test
    void confirmPublished_missingJob_rejectedWithoutWrites() {
        assertThrows(ApiException.class, () -> service.confirmPublished(
                jobId, publishedRequest("12345", "https://example.com/post", "manual evidence", "verified")));
        verifyNoInteractions(reviews, entityManager);
        verify(jobs, never()).save(any());
    }

    @Test
    void confirmPublished_requiresNeedsReviewStatus() {
        job.setStatus("PENDING");
        stubJob();
        assertThrows(ApiException.class, () -> service.confirmPublished(
                jobId, publishedRequest("12345", "https://example.com/post", "manual evidence", "verified")));
        verify(access).admin(workspaceId);
        verifyNoInteractions(reviews, entityManager);
        verify(jobs, never()).save(any());
    }

    @Test
    void confirmPublished_requiresExternalIdAndEvidence() {
        stubJob();
        assertThrows(ApiException.class, () -> service.confirmPublished(
                jobId, publishedRequest(" ", null, "manual evidence", null)));
        assertThrows(ApiException.class, () -> service.confirmPublished(
                jobId, publishedRequest("12345", null, "  ", null)));
        verifyNoInteractions(reviews, entityManager);
        verify(jobs, never()).save(any());
    }

    @Test
    void confirmNotPublished_requiresEvidenceAndNote() {
        stubJob();
        assertThrows(ApiException.class, () -> service.confirmNotPublished(
                jobId, notPublishedRequest(" ", "verified")));
        assertThrows(ApiException.class, () -> service.confirmNotPublished(
                jobId, notPublishedRequest("manual evidence", " ")));
        verifyNoInteractions(reviews, entityManager);
        verify(jobs, never()).save(any());
    }

    @Test
    void confirmNotPublished_rejectsDuplicateDecision() {
        stubJob();
        when(reviews.findByPublishingJob_IdAndAttemptNumber(jobId, 1))
                .thenReturn(Optional.of(new PublishingReview()));
        assertThrows(ApiException.class, () -> service.confirmNotPublished(
                jobId, notPublishedRequest("manual evidence", "confirmed not published")));
        verify(reviews, never()).saveAndFlush(any());
        verify(jobs, never()).save(any());
    }

    @Test
    void confirmPublished_rejectsDuplicateDecision() {
        stubJob();
        when(reviews.findByPublishingJob_IdAndAttemptNumber(jobId, 1))
                .thenReturn(Optional.of(new PublishingReview()));
        assertThrows(ApiException.class, () -> service.confirmPublished(
                jobId, publishedRequest("12345", null, "manual evidence", "verified")));
        verify(reviews, never()).saveAndFlush(any());
        verify(jobs, never()).save(any());
    }

    @Test
    void companyThreadsReviewUsesVerifiedProviderTimestamp() {
        stubJob();
        when(access.userId()).thenReturn(reviewerId);
        User reviewer = mock(User.class);
        when(reviewer.getId()).thenReturn(reviewerId);
        when(entityManager.getReference(User.class, reviewerId)).thenReturn(reviewer);
        when(reviews.saveAndFlush(any(PublishingReview.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("company_sheet_dispatch_jobs"),
                eq(Boolean.class),eq(jobId),eq(workspaceId))).thenReturn(true);
        var at=java.time.OffsetDateTime.parse("2026-12-27T15:01:47Z");
        String url="https://www.threads.com/@account/post/abc";
        when(threadsPublishing.verifyCompanyReviewTimestamp(workspaceId,jobId,"12345",url)).thenReturn(at);
        service.confirmPublished(jobId,publishedRequest("12345",url,"verified","verified"));
        assertEquals(at,job.getPublishedAt());
        assertEquals("PUBLISHED",job.getStatus());
    }

    @Test
    void companyThreadsReviewDoesNotCommitWithoutProviderTimestamp() {
        stubJob();
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("company_sheet_dispatch_jobs"),
                eq(Boolean.class),eq(jobId),eq(workspaceId))).thenReturn(true);
        String url="https://www.threads.com/@account/post/abc";
        when(threadsPublishing.verifyCompanyReviewTimestamp(workspaceId,jobId,"12345",url))
                .thenThrow(new ApiException(org.springframework.http.HttpStatus.CONFLICT,"provider unavailable"));
        assertThrows(ApiException.class,()->service.confirmPublished(jobId,publishedRequest("12345",url,"verified","verified")));
        assertEquals("NEEDS_REVIEW",job.getStatus());
        verify(jobs,never()).save(any());
        verify(reviews,never()).saveAndFlush(any());
    }

    @Test
    void confirmPublished_updatesJobAndRecordsReview() {
        stubJob();
        when(access.userId()).thenReturn(reviewerId);
        User reviewer = mock(User.class);
        when(reviewer.getId()).thenReturn(reviewerId);
        when(entityManager.getReference(User.class, reviewerId)).thenReturn(reviewer);
        when(reviews.saveAndFlush(any(PublishingReview.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.confirmPublished(jobId,
                publishedRequest("12345", "https://example.com/post", "manual evidence", "verified"));

        assertEquals("PUBLISHED", job.getStatus());
        assertEquals("12345", job.getExternalPostId());
        assertEquals("https://example.com/post", job.getPublishedUrl());
        assertNotNull(job.getPublishedAt());
        assertEquals("CONFIRM_PUBLISHED", result.decision());
        assertEquals("manual evidence", result.evidence());
        verify(jobs).save(eq(job));
        verify(reviews).saveAndFlush(any(PublishingReview.class));
    }

    @Test
    void confirmNotPublished_recordsReviewWithoutRequeuingJob() {
        stubJob();
        when(access.userId()).thenReturn(reviewerId);
        User reviewer = mock(User.class);
        when(reviewer.getId()).thenReturn(reviewerId);
        when(entityManager.getReference(User.class, reviewerId)).thenReturn(reviewer);
        when(reviews.saveAndFlush(any(PublishingReview.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var result = service.confirmNotPublished(jobId,
                notPublishedRequest("manual evidence", "confirmed not published"));

        assertEquals("NEEDS_REVIEW", job.getStatus());
        assertEquals("CONFIRM_NOT_PUBLISHED", result.decision());
        assertEquals("manual evidence", result.evidence());
        assertEquals("confirmed not published", result.note());
        verify(jobs, never()).save(any());
        verify(reviews).saveAndFlush(any(PublishingReview.class));
    }

    @Test
    void terminalVideoCanBeAuthorizedOnceWithoutResettingAttempts() {
        stubJob();
        job.setStatus("FAILED");
        job.setAttemptCount(3);
        job.setId(jobId);
        when(access.userId()).thenReturn(reviewerId);
        User reviewer = mock(User.class);
        when(reviewer.getId()).thenReturn(reviewerId);
        when(entityManager.getReference(User.class, reviewerId)).thenReturn(reviewer);
        when(reviews.saveAndFlush(any(PublishingReview.class))).thenAnswer(i -> i.getArgument(0));
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("j.attempt_count=3"),
                eq(Boolean.class),eq(jobId),
                eq(com.socialhub.threads.CompanyThreadsRetryPolicy.TERMINAL_ERROR))).thenReturn(true);
        var result=service.confirmNotPublished(jobId,notPublishedRequest("verified pre-publish ledger","checked Threads"));
        assertEquals("CONFIRM_NOT_PUBLISHED",result.decision());
        assertEquals(3,result.attemptNumber());
        assertEquals(3,job.getAttemptCount());
        assertEquals("PENDING",job.getStatus());
        assertEquals(com.socialhub.threads.CompanyThreadsRetryPolicy.TERMINAL_PROOF,job.getLastError());
        assertNotNull(job.getNextRetryAt());
        assertThrows(ApiException.class, () -> service.confirmNotPublished(jobId,notPublishedRequest("again","again")));
        verify(reviews,times(1)).saveAndFlush(any());
        verify(jobs,times(1)).saveAndFlush(job);
    }

    @Test void terminalHistoryDenialDoesNotAuthorizeVideo() {
        stubJob();
        job.setStatus("FAILED");
        job.setAttemptCount(3);
        assertThrows(ApiException.class, () -> service.confirmNotPublished(jobId,notPublishedRequest("evidence","note")));
        assertEquals("FAILED",job.getStatus());
        verify(reviews,never()).saveAndFlush(any());
        verify(jobs,never()).saveAndFlush(any());
    }

    @Test void uncertainVideoStillCannotBeConfirmedNotPublished() {
        stubJob();
        when(jdbc.queryForObject(org.mockito.ArgumentMatchers.contains("pm.media_type IN ('VIDEO', 'REEL')"),
                eq(Boolean.class),eq(job.getPost().getId()))).thenReturn(true);
        assertThrows(ApiException.class, () -> service.confirmNotPublished(jobId,notPublishedRequest("evidence","note")));
        assertEquals("NEEDS_REVIEW",job.getStatus());
        verify(reviews,never()).saveAndFlush(any());
        verify(jobs,never()).saveAndFlush(any());
    }
}
