package com.socialhub.publishingjob.engine;

import com.socialhub.automation.ratelimit.PublishingClaimGuard;
import com.socialhub.googlesheets.company.CompanySheetDispatchGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.facebookoauth.storage.FacebookTokenStorage;
import com.socialhub.googlesheets.service.ConfirmedLinkSyncService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import com.socialhub.publishingjob.bulk.service.FacebookBulkPilotRules;
import com.socialhub.publishingjob.bulk.service.FanpageSheetRunScope;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FanpageQueueProcessor {

    @Value("${app.publisher-enabled:false}") private boolean publisherEnabled;
    private static final int MAX_ATTEMPTS = 3;

    private static final String UNKNOWN_OUTCOME =
            "Meta publication outcome unknown. Manual verification required.";
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(
                    FanpageQueueProcessor.class
            );

    private static final String MOCK_URL = "http://127.0.0.1:9090";
    private static final String LIVE_URL = "https://graph.facebook.com";
    private static final String VIDEO_LIVE_URL = "https://graph-video.facebook.com";

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final FacebookTokenStorage tokenStorage;
    @Autowired
    private com.socialhub.threads.ThreadsEgressRoutes egress;

    private void lockEgress(UUID jobId){
        if(isLive()){
            if(egress==null)throw new IllegalStateException("Meta egress service unavailable");
            egress.lockJobAccount(jobId);
        }
    }
    private HttpClient graphClient(UUID jobId){
        HttpClient fallback=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        if(isMock())return fallback;
        if(egress==null)throw new IllegalStateException("Meta egress service unavailable");
        return egress.forJob(jobId,fallback);
    }

    // Optional API-role service. Keep the existing constructor and lazy resolution.
    @Autowired
    private ObjectProvider<ConfirmedLinkSyncService> confirmedLinkSync;
    @Value("${META_GRAPH_VERSION:v23.0}")
    private String graphVersion;

    @Value("${PUBLISHER_BATCH_SIZE:5}")
    private int batchSize;

    @Value("${FACEBOOK_MULTI_JOB_ENABLED:false}")
    private boolean multiJobEnabled;

    @Value("${FACEBOOK_MULTI_JOB_NOT_BEFORE:}")
    private String multiJobNotBefore;

    @Value("${META_BASE_URL:http://127.0.0.1:9090}")
    private String metaBaseUrl;

    @Value("${FACEBOOK_PUBLISHING_MODE:MOCK}")
    private String publishingMode;

    @Value("${FACEBOOK_LIVE_JOB_ID:}")
    private String liveJobId;

    // Fail-closed allowlist for Phase 2C exact-job LIVE tests.
    // This guard is intentionally separate from the optional connection selector.
    @Value("${FACEBOOK_LIVE_ALLOWED_PAGE_ID:}")
    private String liveAllowedPageId;

    @Value("${FACEBOOK_BULK_ENABLED:false}")
    private boolean bulkEnabled;

    @Value("${FACEBOOK_MOCK_BULK_RUN_ID:}")
    private String mockBulkRunId;

    @Value("${FACEBOOK_MOCK_JOB_ID:}")
    private String mockJobId;

    @Value("${FACEBOOK_MOCK_PREFLIGHT_RETRY_ENABLED:false}")
    private boolean mockPreflightRetryEnabled;

    @Value("${FACEBOOK_MAX_IMAGES_PER_POST:10}")
    private int maxImagesPerPost;

    // Facebook Reels use a separate START -> RUPLOAD -> FINISH API.
    // Explicitly disabled by default and independent of standard video publishing.
    @Value("${app.facebook.reels-publishing-enabled:false}")
    private boolean reelsPublishingEnabled;

    // Separate opt-in: video uploads are never used by photo/bulk jobs by accident.
    @Value("${app.facebook.video-publishing-enabled:false}")
    private boolean videoPublishingEnabled;

    // Optional, Page-scoped multi-Facebook selection. Both values must be set together.
    // If unset, LIVE publishing continues using the previously tested legacy Page token.
    @Value("${FACEBOOK_LIVE_CONNECTION_PAGE_ID:}")
    private String liveConnectionPageId;

    @Value("${FACEBOOK_LIVE_CONNECTION_USER_ID:}")
    private String liveConnectionUserId;


    @Value("${app.facebook.bulk-pilot-run-id:}")
    private String pilotRunId;
    @Value("${app.facebook.sheet-run.enabled:false}")
    private boolean sheetRunEnabled;
    @Value("${app.facebook.sheet-run.workspace-id:}")
    private String sheetRunWorkspace;

    private FanpageSheetRunScope.Scope sheetScope(UUID run) {
        return FanpageSheetRunScope.forRun(db, sheetRunWorkspace, liveAllowedPageId,run);
    }

    @Value("${app.facebook.bulk-av-enabled:false}")
    private boolean bulkAvEnabled;

    @Value("${app.facebook.video-auto-verify-enabled:false}")
    private boolean videoAutoVerify;

    @Value("${app.facebook.reels-auto-verify-enabled:false}")
    private boolean reelAutoVerify;

    private UUID pilotRun() {
        return FacebookBulkPilotRules.runId(pilotRunId);
    }

    private boolean bulkVideoAllowed() {
        return isBulkLive() && (sheetRunEnabled || (bulkAvEnabled && pilotRun() != null && videoPublishingEnabled && videoAutoVerify));
    }

    private boolean bulkReelAllowed() {
        return isBulkLive() && (sheetRunEnabled || (bulkAvEnabled && pilotRun() != null && reelsPublishingEnabled && reelAutoVerify));
    }

    private record ClaimedJob(UUID id, int attempt, UUID run) {
        private ClaimedJob(UUID id, int attempt) {
            this(id, attempt, null);
        }
    }

    private boolean isLive() {
        return "LIVE".equalsIgnoreCase(publishingMode);
    }

    private boolean isBulkLive() {
        return isLive() && bulkEnabled;
    }

    private boolean isBulkProcessing() {
        return bulkEnabled && (isMock() || isLive());
    }

    private UUID targetMockBulkRunId() {
        if (!isMock() || !bulkEnabled) {
            return null;
        }
        if (mockBulkRunId == null || mockBulkRunId.isBlank()) {
            throw new IllegalStateException(
                    "MOCK Bulk requires FACEBOOK_MOCK_BULK_RUN_ID"
            );
        }
        try {
            return UUID.fromString(mockBulkRunId.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Invalid FACEBOOK_MOCK_BULK_RUN_ID", e
            );
        }
    }

    private UUID targetMockJobId() {
        if (!isMock() || bulkEnabled) {
            return null;
        }
        if (mockJobId == null || mockJobId.isBlank()) {
            throw new IllegalStateException(
                    "Single MOCK requires FACEBOOK_MOCK_JOB_ID"
            );
        }
        try {
            return UUID.fromString(mockJobId.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Invalid FACEBOOK_MOCK_JOB_ID", e
            );
        }
    }

    private boolean isMock() {
        return "MOCK".equalsIgnoreCase(publishingMode);
    }

    private UUID configuredLiveJobId() {
        if (!isLive() || isBulkLive() || multiJobEnabled) {
            return null;
        }

        if (liveJobId == null || liveJobId.isBlank()) {
            throw new IllegalStateException(
                    "Single LIVE mode requires app.facebook.live-job-id"
            );
        }

        return UUID.fromString(liveJobId.trim());
    }

    private void validateConfiguration() {
        validateConfiguration(false);
    }

    private void validateConfiguration(boolean exactQueuedJob) {
        if (sheetRunEnabled && (!isBulkLive() || pilotRun() != null || bulkAvEnabled || (!FanpageSheetRunScope.automatic(sheetRunWorkspace, liveAllowedPageId) && FanpageSheetRunScope.parse(sheetRunWorkspace, liveAllowedPageId) == null) || exactQueuedJob)) {
            throw new IllegalStateException("Sheet run requires scoped LIVE bulk mode, without a static pilot or exact queue mode");
        }

        if (pilotRun() != null && !isBulkLive()) {
            throw new IllegalStateException("Facebook bulk pilot requires LIVE bulk mode");
        }
        if (isBulkLive() && bulkAvEnabled && pilotRun() == null) {
            throw new IllegalStateException("Facebook bulk VIDEO/REEL pilot requires app.facebook.bulk-pilot-run-id");
        }
        if (!isMock() && !isLive()) {
            throw new IllegalStateException(
                    "Unsupported Facebook publishing mode"
            );
        }

        if (isMock()) {

            // Fail closed before selecting jobs in either MOCK mode.
            if (bulkEnabled) {
                targetMockBulkRunId();
            } else {
                targetMockJobId();
            }

            if (!MOCK_URL.equals(metaBaseUrl)) {
                throw new IllegalStateException(
                        "MOCK mode requires localhost mock server"
                );
            }

        } else {

            if (!LIVE_URL.equals(metaBaseUrl)) {
                throw new IllegalStateException(
                        "LIVE mode requires https://graph.facebook.com"
                );
            }

            if (!isBulkLive() && !exactQueuedJob) {
                configuredLiveJobId();
            }
        }

        if (!graphVersion.matches("v[0-9]+\\.[0-9]+")) {
            throw new IllegalStateException(
                    "Invalid Meta Graph API version"
            );
        }

        if (isLive() && multiJobEnabled && !isBulkLive()) {
            multiJobStartTime();
        }

        if (maxImagesPerPost < 1) {
            throw new IllegalStateException(
                    "FACEBOOK_MAX_IMAGES_PER_POST must be positive"
            );
        }

        if (batchSize < 1) {
            throw new IllegalStateException(
                    "Publisher batch size must be positive"
            );
        }
    }

    private OffsetDateTime multiJobStartTime() {
        if (multiJobNotBefore == null || multiJobNotBefore.isBlank()) {
            throw new IllegalStateException(
                    "FACEBOOK_MULTI_JOB_NOT_BEFORE is required for Multi-Job LIVE"
            );
        }

        try {
            return OffsetDateTime.parse(multiJobNotBefore.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalStateException(
                    "Invalid FACEBOOK_MULTI_JOB_NOT_BEFORE: "
                            + multiJobNotBefore,
                    ex
            );
        }
    }

    private RestClient createClient(HttpClient httpClient) {

        JdkClientHttpRequestFactory factory =
                new JdkClientHttpRequestFactory(httpClient);

        factory.setReadTimeout(Duration.ofSeconds(60));

        return RestClient.builder()
                .baseUrl(metaBaseUrl)
                .requestFactory(factory)
                .build();
    }

    public void processBatch() {

        log.info(
                "[FANPAGE WORKER] mode={} | bulk={} | multiJob={} | liveJobId={} | batchSize={}",
                publishingMode,
                bulkEnabled,
                multiJobEnabled,
                liveJobId,
                batchSize

        );

        validateConfiguration();
        reconcileAbandonedJobs();

        int limit = isBulkProcessing()
                ? Math.min(batchSize, 5)
                : isLive() && !multiJobEnabled
                ? 1
                : Math.min(batchSize, 5);

        // Single MOCK must never process more than the explicitly selected job.
        if (isMock() && !bulkEnabled) {
            limit = 1;
        }

        for (int i = 0; i < limit; i++) {

            ClaimedJob job = isBulkProcessing()
                    ? claimBulk()
                    : claim();

            if (job == null) {
                log.warn("[FANPAGE WORKER] No eligible job found");
                return;
            }

            log.info("[FANPAGE WORKER] Claimed job={}", job.id());

            publish(job);
        }
    }


    private ClaimedJob claim() {

        UUID targetJobId = isMock()
                ? targetMockJobId()
                : configuredLiveJobId();
        boolean automaticLive = isLive() && multiJobEnabled;
        OffsetDateTime autoNotBefore = automaticLive ? multiJobStartTime() : null;
        if (isBulkProcessing()) {
            throw new IllegalStateException(
                    "Bulk publishing must use claimBulk(), not claim()"
            );
        }

        return transactions.execute(status -> {

            List<ClaimedJob> claimed = db.query("""
                            WITH picked AS (
                                SELECT j.id
                                FROM publishing_jobs j
                                JOIN social_accounts a
                                    ON a.id = j.social_account_id
                                JOIN posts p
                                    ON p.id = j.post_id
                            
                                WHERE (
                                    (CAST(? AS BOOLEAN) = TRUE
                                        AND j.status = 'PENDING'
                                        AND j.external_post_id IS NULL)
                                    OR
                                    (CAST(? AS BOOLEAN) = FALSE
                                        AND j.status IN ('PENDING', 'FAILED'))
                                )
                                  AND a.platform = 'FACEBOOK_PAGE'
                                  AND a.status = 'CONNECTED'
                                  AND NOT EXISTS (SELECT 1 FROM company_sheet_draft_rows cd WHERE cd.post_id=j.post_id)
                                  AND (
                                      (j.facebook_connection_id IS NOT NULL AND EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          WHERE fc.id = j.facebook_connection_id AND fc.social_account_id = a.id
                                            AND fc.status = 'CONNECTED'
                                            AND NULLIF(BTRIM(fc.access_token_encrypted), '') IS NOT NULL
                                            AND (fc.token_expires_at IS NULL OR fc.token_expires_at > CURRENT_TIMESTAMP)
                                            AND NOT EXISTS (SELECT 1 FROM facebook_authorized_identities fi
                                                WHERE fi.workspace_id = a.workspace_id AND fi.facebook_user_id = fc.facebook_user_id
                                                  AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED')
                                                    OR fi.token_expires_at <= CURRENT_TIMESTAMP))
                                      )) OR (j.facebook_connection_id IS NULL AND NOT EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          LEFT JOIN facebook_authorized_identities fi ON fi.workspace_id = a.workspace_id
                                              AND fi.facebook_user_id = fc.facebook_user_id
                                          WHERE fc.social_account_id = a.id AND (
                                              fc.status IN ('DISCONNECTED','IDENTITY_BLOCKED','PERMISSION_BLOCKED') OR
                                              fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR
                                              fi.token_expires_at <= CURRENT_TIMESTAMP
                                          )
                                      ))
                                  )
                                  AND p.status IN ('READY', 'SCHEDULED')
                            
                                  -- Facebook video/reel uploads can complete asynchronously.
                                  -- Never claim a second attempt for these media types,
                                  -- even if a review mistakenly re-queued the job.
                                  AND (
                                      j.attempt_count = 0
                                      OR NOT EXISTS (
                                          SELECT 1 FROM post_media video_media
                                          WHERE video_media.post_id = j.post_id
                                            AND video_media.media_type IN ('REEL', 'VIDEO')
                                      )
                                  )
                            
                                  -- Once Meta has accepted a Reel FINISH or video upload,
                                  -- a later review/retry must never send the same job again.
                                  AND NOT EXISTS (
                                      SELECT 1 FROM publishing_attempts historical
                                      WHERE historical.publishing_job_id = j.id
                                        AND (
                                            historical.error_message LIKE 'Facebook Reel FINISH accepted%'
                                            OR historical.error_message LIKE 'Video uploaded to Meta%'
                                        )
                                  )
                                  AND p.approval_status = 'APPROVED'
                                  AND (
                                      (j.attempt_count = 0
                                          AND j.external_post_id IS NULL
                                          AND j.published_at IS NULL
                                          AND j.published_url IS NULL)
                                      OR (
                                          -- Exactly one explicitly enabled retry for the known
                                          -- pre-network token guard failure, in single MOCK only.
                                          CAST(? AS BOOLEAN) = TRUE
                                          AND j.status = 'FAILED'
                                          AND j.attempt_count = 1
                                          AND j.last_error = 'MOCK TEST BLOCKED: Expected mock token'
                                          AND j.external_post_id IS NULL
                                          AND j.published_at IS NULL
                                          AND j.published_url IS NULL
                                          AND EXISTS (
                                              SELECT 1 FROM publishing_attempts pa
                                              WHERE pa.publishing_job_id = j.id
                                                AND pa.attempt_number = 1
                                                AND pa.status = 'FAILED'
                                                AND pa.error_message = 'MOCK TEST BLOCKED: Expected mock token'
                                          )
                                          AND NOT EXISTS (
                                              SELECT 1 FROM facebook_photo_upload_progress pu
                                              WHERE pu.publishing_job_id = j.id
                                          )
                                          AND NOT EXISTS (
                                              SELECT 1 FROM facebook_feed_publish_progress fp
                                              WHERE fp.publishing_job_id = j.id
                                          )
                                      )
                                      OR (
                                          j.status = 'PENDING'
                                          AND j.attempt_count BETWEEN 1 AND 2
                                          AND j.external_post_id IS NULL
                                          AND j.published_at IS NULL
                                          AND j.published_url IS NULL
                                          AND EXISTS (
                                              SELECT 1 FROM publishing_reviews r
                                              WHERE r.publishing_job_id = j.id
                                                AND r.attempt_number = j.attempt_count
                                                AND r.decision = 'CONFIRM_NOT_PUBLISHED'
                                                AND NULLIF(BTRIM(r.evidence), '') IS NOT NULL
                                                AND NULLIF(BTRIM(r.note), '') IS NOT NULL
                                          )
                                      )
                                  )
                            
                                  -- Không lấy job thuộc Facebook Bulk Run.
                                  AND NOT EXISTS (
                                      SELECT 1
                                      FROM facebook_bulk_run_jobs bj
                                      WHERE bj.publishing_job_id = j.id
                                  )
                            
                                  -- Giữ nguyên logic Campaign.
                                  AND (
                                      NOT EXISTS (
                                          SELECT 1
                                          FROM campaign_jobs cj
                                          WHERE cj.publishing_job_id = j.id
                                      )
                                      OR EXISTS (
                                          SELECT 1
                                          FROM campaign_jobs cj
                                          JOIN campaigns c
                                              ON c.id = cj.campaign_id
                                          WHERE cj.publishing_job_id = j.id
                                            AND c.status = 'RUNNING'
                                      )
                                  )
                            
                                  AND COALESCE(
                                      j.scheduled_at,
                                      j.created_at
                                  ) <= NOW()
                            
                                  -- Prevent an initial automatic publish when the
                                  -- scheduled time is more than five minutes overdue.
                                  -- A manually reviewed retry (attempt_count > 0)
                                  -- remains governed by the existing review checks.
                                  AND (
                                      j.attempt_count > 0
                                      OR COALESCE(
                                          j.scheduled_at,
                                          j.created_at
                                      ) >= NOW() - INTERVAL '5 minutes'
                                  )
                            
                                  AND (
                                      j.next_retry_at IS NULL
                                      OR j.next_retry_at <= NOW()
                                  )
                            
                                  -- AUTO LIVE: only jobs created after the configured safety cutoff.
                                  AND (
                                      CAST(? AS BOOLEAN) = FALSE
                                      OR j.created_at >= CAST(? AS TIMESTAMPTZ)
                                      -- An older job can only pass via a reviewed retry above.
                                      OR j.attempt_count > 0
                                  )
                            
                                  AND j.attempt_count < ?
                            
                                  -- LIVE: chỉ lấy đúng job được chỉ định.
                                  -- MOCK: lấy job theo queue.
                                  AND (
                                      CAST(? AS UUID) IS NULL
                                      OR j.id = CAST(? AS UUID)
                                  )
                            
                                ORDER BY
                                    COALESCE(
                                        j.next_retry_at,
                                        j.scheduled_at,
                                        j.created_at
                                    ),
                                    j.created_at
                            
                                FOR UPDATE OF j SKIP LOCKED
                                LIMIT 1
                            )
                            
                            UPDATE publishing_jobs j
                            SET
                                status = 'PROCESSING',
                                attempt_count = j.attempt_count + 1,
                                processing_started_at = NOW(),
                                locked_until = NOW() + INTERVAL '10 minutes',
                                next_retry_at = NULL
                            FROM picked
                            WHERE j.id = picked.id
                            
                            RETURNING j.id, j.attempt_count
                            """,
                    (rs, rowNum) -> new ClaimedJob(
                            rs.getObject("id", UUID.class),
                            rs.getInt("attempt_count")
                    ),
                    automaticLive,
                    automaticLive,
                    isMock() && !bulkEnabled && mockPreflightRetryEnabled,
                    automaticLive,
                    autoNotBefore,
                    MAX_ATTEMPTS,
                    targetJobId,
                    targetJobId
            );

            if (claimed.isEmpty()) {
                return null;
            }

            ClaimedJob job = claimed.getFirst();
            lockEgress(job.id());
            if (isLive()) {
                var admission = PublishingClaimGuard.check(db, job.id());
                if (admission != PublishingClaimGuard.Decision.ALLOWED) {
                    status.setRollbackOnly();
                    log.warn("[FANPAGE] Admission denied before network: {}", admission);
                    return null;
                }
            }

            db.update("""
                            INSERT INTO publishing_attempts (
                                publishing_job_id,
                                attempt_number,
                                status
                            )
                            VALUES (?, ?, 'PROCESSING')
                            """,
                    job.id(),
                    job.attempt()
            );

            return job;
        });
    }


    private ClaimedJob claimBulk() {

        if (!isBulkProcessing()) {
            throw new IllegalStateException(
                    "Bulk claim requires enabled MOCK or LIVE bulk mode"
            );
        }

        // Existing TEXT/IMAGE LIVE remains compatible when no pilot is configured.
        // AV is opt-in and requires an exact run. MOCK remains confined to its own run.
        if (sheetRunEnabled) {
            for (UUID run : FanpageSheetRunScope.dueRuns(db)) {
                var claimed=claimBulkRun(run);
                if (claimed!=null) return claimed;
            }
            return null;
        }
        return claimBulkRun(isMock() ? targetMockBulkRunId() : pilotRun());
    }

    private ClaimedJob claimBulkRun(UUID targetRunId) {
        return transactions.execute(status -> {
            if (sheetRunEnabled && !FanpageSheetRunScope.runInScope(db,sheetScope(targetRunId),targetRunId)) return null;
            if (sheetRunEnabled && targetRunId == null) return null;
            if (isLive() && bulkAvEnabled && targetRunId == null)
                throw new IllegalStateException("Bulk AV requires an exact pilot run");
            // Exact LIVE pilot requires explicit DB opt-in. MOCK retains existing behavior.
            if (isLive() && !com.socialhub.publishingjob.bulk.service.FanpagePilotGate.permitsClaim(db, targetRunId)) {
                return null;
            }


            List<ClaimedJob> claimed = db.query("""
                            WITH picked AS (
                                SELECT j.id
                                FROM publishing_jobs j
                            
                                JOIN facebook_bulk_run_jobs bj
                                    ON bj.publishing_job_id = j.id
                            
                                JOIN facebook_bulk_runs br
                                    ON br.id = bj.bulk_run_id
                            
                                JOIN social_accounts a
                                    ON a.id = j.social_account_id
                            
                                JOIN posts p
                                    ON p.id = j.post_id
                            
                                WHERE br.status = 'RUNNING'
                                  AND (CAST(? AS UUID) IS NULL OR br.id = CAST(? AS UUID))
                            
                                  AND br.workspace_id = p.workspace_id
                                  AND br.workspace_id = a.workspace_id
                            
                                  AND j.status = 'PENDING'
                                  AND j.attempt_count = 0
                                  AND j.external_post_id IS NULL
                                  AND j.published_at IS NULL
                                  AND j.published_url IS NULL
                            
                                  AND a.platform = 'FACEBOOK_PAGE'
                                  AND a.status = 'CONNECTED'
                                  AND NOT EXISTS (SELECT 1 FROM company_sheet_draft_rows cd WHERE cd.post_id=j.post_id)
                                  AND (CAST(? AS UUID) IS NULL OR j.facebook_connection_id IS NOT NULL)
                                  AND (
                                      (j.facebook_connection_id IS NOT NULL AND EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          WHERE fc.id = j.facebook_connection_id AND fc.social_account_id = a.id
                                            AND fc.status = 'CONNECTED'
                                            AND NULLIF(BTRIM(fc.access_token_encrypted), '') IS NOT NULL
                                            AND (fc.token_expires_at IS NULL OR fc.token_expires_at > CURRENT_TIMESTAMP)
                                            AND NOT EXISTS (SELECT 1 FROM facebook_authorized_identities fi
                                                WHERE fi.workspace_id = a.workspace_id AND fi.facebook_user_id = fc.facebook_user_id
                                                  AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED')
                                                    OR fi.token_expires_at <= CURRENT_TIMESTAMP))
                                      )) OR (j.facebook_connection_id IS NULL AND NOT EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          LEFT JOIN facebook_authorized_identities fi ON fi.workspace_id = a.workspace_id
                                              AND fi.facebook_user_id = fc.facebook_user_id
                                          WHERE fc.social_account_id = a.id AND (
                                              fc.status IN ('DISCONNECTED','IDENTITY_BLOCKED','PERMISSION_BLOCKED') OR
                                              fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR
                                              fi.token_expires_at <= CURRENT_TIMESTAMP
                                          )
                                      ))
                                  )
                            
                                  AND p.status IN ('READY', 'SCHEDULED')
                                  AND p.approval_status = 'APPROVED'
                            
                                  AND NOT EXISTS (
                                      SELECT 1
                                      FROM campaign_jobs cj
                                      WHERE cj.publishing_job_id = j.id
                                  )
                            
                                  AND (
                            """ + FacebookBulkPilotRules.MEDIA_ELIGIBLE + """
                                  )
                            
                                  AND COALESCE(
                                      j.scheduled_at,
                                      j.created_at
                                  ) <= NOW()
                            
                                  -- Bulk publishing is first-attempt only.
                                  -- Never automatically publish an overdue bulk job.
                                  AND COALESCE(
                                      j.scheduled_at,
                                      j.created_at
                                  ) >= NOW() - INTERVAL '5 minutes'
                            
                                  AND (
                                      j.next_retry_at IS NULL
                                      OR j.next_retry_at <= NOW()
                                  )
                            
                                ORDER BY
                                    COALESCE(
                                        j.scheduled_at,
                                        j.created_at
                                    ),
                                    j.created_at
                            
                                FOR UPDATE OF j SKIP LOCKED
                                LIMIT 1
                            )
                            
                            UPDATE publishing_jobs j
                            
                            SET status = 'PROCESSING',
                                attempt_count = j.attempt_count + 1,
                                processing_started_at = NOW(),
                                locked_until = NOW()
                                    + INTERVAL '10 minutes',
                                next_retry_at = NULL
                            
                            FROM picked
                            
                            WHERE j.id = picked.id
                            
                            RETURNING j.id, j.attempt_count
                            """,
                    (rs, rowNum) -> new ClaimedJob(
                            rs.getObject("id", UUID.class),
                            rs.getInt("attempt_count"), targetRunId
                    ),
                    targetRunId,
                    targetRunId,
                    isLive() ? targetRunId : null,
                    maxImagesPerPost,
                    bulkVideoAllowed(),
                    bulkReelAllowed()
            );

            if (claimed.isEmpty()) {
                return null;
            }

            ClaimedJob job = claimed.getFirst();
            lockEgress(job.id());
            if (isLive()) {
                var admission = PublishingClaimGuard.check(db, job.id());
                if (admission != PublishingClaimGuard.Decision.ALLOWED) {
                    status.setRollbackOnly();
                    log.warn("[FANPAGE] Admission denied before network: {}", admission);
                    return null;
                }
            }

            db.update("""
                            INSERT INTO publishing_attempts (
                                publishing_job_id,
                                attempt_number,
                                status
                            )
                            VALUES (?, ?, 'PROCESSING')
                            """,
                    job.id(),
                    job.attempt()
            );

            return job;
        });
    }

    // Application-side cap only; Meta may reject larger attached_media requests.
    // Start with 10 in production; raise cautiously for controlled LIVE tests.


    /**
     * Deny an unapproved (or no longer executable) job immediately before
     * any outbound Meta request. All SQL claim paths also require approval.
     * <p>
     * Important: a separate approval-revocation transaction can still race
     * this read. The revocation path must coordinate with in-flight workers
     * for a strict no-publish-after-revoke guarantee.
     */
    private void requireApprovedForPublish(ClaimedJob job) {
        Boolean permitted = db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM publishing_jobs j
                    JOIN posts p ON p.id = j.post_id
                    JOIN social_accounts a ON a.id = j.social_account_id
                    WHERE j.id = ?
                      AND j.status = 'PROCESSING'
                      AND j.attempt_count = ?
                      AND p.approval_status = 'APPROVED'
                      AND p.status IN ('READY', 'SCHEDULED')
                      AND a.platform = 'FACEBOOK_PAGE'
                      AND a.status = 'CONNECTED'
                                  AND (
                                      (j.facebook_connection_id IS NOT NULL AND EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          WHERE fc.id = j.facebook_connection_id AND fc.social_account_id = a.id
                                            AND fc.status = 'CONNECTED'
                                            AND NULLIF(BTRIM(fc.access_token_encrypted), '') IS NOT NULL
                                            AND (fc.token_expires_at IS NULL OR fc.token_expires_at > CURRENT_TIMESTAMP)
                                            AND NOT EXISTS (SELECT 1 FROM facebook_authorized_identities fi
                                                WHERE fi.workspace_id = a.workspace_id AND fi.facebook_user_id = fc.facebook_user_id
                                                  AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED')
                                                    OR fi.token_expires_at <= CURRENT_TIMESTAMP))
                                      )) OR (j.facebook_connection_id IS NULL AND NOT EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          LEFT JOIN facebook_authorized_identities fi ON fi.workspace_id = a.workspace_id
                                              AND fi.facebook_user_id = fc.facebook_user_id
                                          WHERE fc.social_account_id = a.id AND (
                                              fc.status IN ('DISCONNECTED','IDENTITY_BLOCKED','PERMISSION_BLOCKED') OR
                                              fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR
                                              fi.token_expires_at <= CURRENT_TIMESTAMP
                                          )
                                      ))
                                  )
                      AND a.workspace_id = p.workspace_id
                )
                """, Boolean.class, job.id(), job.attempt());
        if (!Boolean.TRUE.equals(permitted)) {
            throw new IllegalStateException(
                    "Publishing blocked: post is not approved or job is no longer eligible"
            );
        }
    }

    /**
     * Phase 2C exact-job entry point; never scans unrelated publishing_jobs.
     * Scheduler/bulk selectors must NOT call this method. Only a strictly gated
     * queue executor may call it. This path is first-attempt only.
     */
    public void publishQueuedJob(UUID jobId) {
        if (jobId == null) {
            throw new IllegalArgumentException("Queue jobId is required");
        }
        if (!isLive() || bulkEnabled || multiJobEnabled || !LIVE_URL.equals(metaBaseUrl)) {
            throw new IllegalStateException("Queued Facebook execution requires single LIVE Graph API mode");
        }
        // Exact-job LIVE is fail closed. A queue message must never select
        // a different post or Page, even if the outbox dispatched it.
        UUID allowedJobId;
        try {
            allowedJobId = UUID.fromString(liveJobId == null ? "" : liveJobId.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("FACEBOOK_LIVE_JOB_ID must be a valid UUID before LIVE execution");
        }
        if (!allowedJobId.equals(jobId)) {
            throw new IllegalStateException("Queued Facebook job is not the explicitly allowed LIVE Job ID");
        }
        String allowedPageId = liveAllowedPageId == null ? "" : liveAllowedPageId.trim();
        if (!allowedPageId.matches("[0-9]+")) {
            throw new IllegalStateException("FACEBOOK_LIVE_ALLOWED_PAGE_ID must be a numeric Page ID");
        }
        if (!graphVersion.matches("v[0-9]+\\.[0-9]+")) {
            throw new IllegalStateException("Invalid Graph API version");
        }
        if (maxImagesPerPost < 1) {
            throw new IllegalStateException("Invalid maximum image count");
        }
        ClaimedJob claimed = transactions.execute(status -> {
            List<ClaimedJob> rows = db.query("""
                            UPDATE publishing_jobs j
                            SET status='PROCESSING', attempt_count=j.attempt_count+1,
                                processing_started_at=NOW(), locked_until=NOW()+INTERVAL '10 minutes',
                                next_retry_at=NULL
                            FROM posts p, social_accounts a
                            WHERE j.id=? AND j.post_id=p.id AND j.social_account_id=a.id
                              AND j.status='PENDING' AND j.attempt_count=0
                              AND j.external_post_id IS NULL AND j.published_at IS NULL
                              AND j.published_url IS NULL
                              AND a.platform='FACEBOOK_PAGE' AND a.status='CONNECTED'
                                  AND NOT EXISTS(SELECT 1 FROM company_sheet_draft_rows cd WHERE cd.post_id=j.post_id)
                                  AND (
                                      (j.facebook_connection_id IS NOT NULL AND EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          WHERE fc.id = j.facebook_connection_id AND fc.social_account_id = a.id
                                            AND fc.status = 'CONNECTED'
                                            AND NULLIF(BTRIM(fc.access_token_encrypted), '') IS NOT NULL
                                            AND (fc.token_expires_at IS NULL OR fc.token_expires_at > CURRENT_TIMESTAMP)
                                            AND NOT EXISTS (SELECT 1 FROM facebook_authorized_identities fi
                                                WHERE fi.workspace_id = a.workspace_id AND fi.facebook_user_id = fc.facebook_user_id
                                                  AND (fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED')
                                                    OR fi.token_expires_at <= CURRENT_TIMESTAMP))
                                      )) OR (j.facebook_connection_id IS NULL AND NOT EXISTS (
                                          SELECT 1 FROM facebook_page_connections fc
                                          LEFT JOIN facebook_authorized_identities fi ON fi.workspace_id = a.workspace_id
                                              AND fi.facebook_user_id = fc.facebook_user_id
                                          WHERE fc.social_account_id = a.id AND (
                                              fc.status IN ('DISCONNECTED','IDENTITY_BLOCKED','PERMISSION_BLOCKED') OR
                                              fi.health_status IN ('DISCONNECTED','REAUTH_REQUIRED') OR
                                              fi.token_expires_at <= CURRENT_TIMESTAMP
                                          )
                                      ))
                                  )
                              AND a.external_account_id = ?
                              AND a.workspace_id=p.workspace_id
                              AND NOT EXISTS (
                                SELECT 1 FROM facebook_bulk_run_jobs bj
                                WHERE bj.publishing_job_id = j.id
                              )
                              AND NULLIF(BTRIM(a.access_token_encrypted),'') IS NOT NULL
                              AND (a.token_expires_at IS NULL OR a.token_expires_at>NOW())
                              AND p.status IN ('READY','SCHEDULED')
                              AND p.approval_status='APPROVED'
                              AND NULLIF(BTRIM(p.content),'') IS NOT NULL
                              AND COALESCE(j.scheduled_at,j.created_at)<=NOW()
                              AND COALESCE(j.scheduled_at,j.created_at)>=NOW()-INTERVAL '5 minutes'
                              AND NOT EXISTS (
                                SELECT 1 FROM post_media m WHERE m.post_id=p.id
                                AND (m.media_type IS DISTINCT FROM 'IMAGE'
                                  OR NULLIF(BTRIM(m.public_url),'') IS NULL)
                              )
                              AND (SELECT COUNT(*) FROM post_media m WHERE m.post_id=p.id) <= ?
                              AND (
                                NOT EXISTS (SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)
                                OR EXISTS (SELECT 1 FROM campaign_jobs cj
                                    JOIN campaigns c ON c.id=cj.campaign_id
                                    WHERE cj.publishing_job_id=j.id AND c.status='RUNNING')
                              )
                            RETURNING j.id,j.attempt_count
                            """, (rs, i) -> new ClaimedJob(
                            rs.getObject("id", UUID.class), rs.getInt("attempt_count")),
                    jobId, allowedPageId, maxImagesPerPost);
            if (rows.isEmpty()) return null;
            ClaimedJob item = rows.getFirst();
            lockEgress(item.id());
            var admission = PublishingClaimGuard.check(db, item.id());
            if (admission != PublishingClaimGuard.Decision.ALLOWED) {
                status.setRollbackOnly();
                log.warn("[FANPAGE EXACT] Admission denied before network: {}", admission);
                return null;
            }
            db.update("""
                    INSERT INTO publishing_attempts(publishing_job_id,attempt_number,status)
                    VALUES (?,?,'PROCESSING')
                    """, item.id(), item.attempt());
            return item;
        });
        if (claimed == null) {
            throw new IllegalStateException("Queued Facebook job is no longer eligible; nothing was sent");
        }
        log.info("[FACEBOOK QUEUED] Claimed exact job={}", jobId);
        publish(claimed, true);
    }

    private void publish(ClaimedJob job) {
        publish(job, false);
    }

    public boolean companyReady(){return publisherEnabled && isLive() && LIVE_URL.equals(metaBaseUrl)
            && graphVersion!=null && graphVersion.matches("v[0-9]+\\.[0-9]+") && maxImagesPerPost>=1;}
    public String publishCompanySheet(UUID jobId,CompanySheetDispatchGuard guard){
        if(!guard.fanpageEnabled()||!companyReady()) throw new IllegalStateException("Company Fanpage LIVE is disabled");
        guard.verifyFanpageJob(jobId);
        if(Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM post_media m JOIN publishing_jobs j ON j.post_id=m.post_id
                WHERE j.id=? AND ((m.media_type='VIDEO' AND NOT ?) OR (m.media_type='REEL' AND NOT ?)))
            """,Boolean.class,jobId,videoPublishingEnabled||sheetRunEnabled,reelsPublishingEnabled||sheetRunEnabled)))
            throw new IllegalStateException("Company video/reel publishing is disabled");
        var claimed=transactions.execute(tx->{
            guard.lockForFanpageClaim(jobId);
            var rows=db.query("""
                UPDATE publishing_jobs j SET status='PROCESSING',attempt_count=1,processing_started_at=NOW(),
                  locked_until=NOW()+INTERVAL '10 minutes',next_retry_at=NULL
                WHERE j.id=? AND j.status='PENDING' AND j.attempt_count=0 AND coalesce(j.scheduled_at,j.created_at)<=now()
                  AND EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m JOIN company_sheet_sources s ON s.id=m.source_id
                      WHERE m.job_id=j.id AND s.target_platform='FACEBOOK_PAGE')
                RETURNING j.id,j.attempt_count
                """,(rs,n)->new ClaimedJob(rs.getObject(1,UUID.class),rs.getInt(2)),jobId);
            if(rows.size()!=1)return null;
            lockEgress(jobId);
            if(PublishingClaimGuard.checkCompanyFanpage(db,jobId)!=PublishingClaimGuard.Decision.ALLOWED){tx.setRollbackOnly();return null;}
            guard.checkFanpageLocalClaim(jobId);
            db.update("INSERT INTO publishing_attempts(publishing_job_id,attempt_number,status) VALUES (?,1,'PROCESSING')",jobId);
            return rows.getFirst();
        });
        if(claimed!=null)publish(claimed,false,guard);
        return db.queryForObject("SELECT status FROM publishing_jobs WHERE id=?",String.class,jobId);
    }
    private void publish(ClaimedJob job, boolean exactQueuedJob) {publish(job,exactQueuedJob,null);}
    private void publish(ClaimedJob job, boolean exactQueuedJob,CompanySheetDispatchGuard company) {
        boolean requestMayHaveBeenSent = false;

        try {
            // Defensive check after claiming the job, before processing its payload.
            requireApprovedForPublish(job);
            if(company!=null)company.verifyFanpageJob(job.id());
            UUID exactRun = company!=null ? null : sheetRunEnabled ? job.run() : pilotRun();
            var resolvedSheetScope = company==null && sheetRunEnabled ? sheetScope(exactRun) : null;
            if (company==null && sheetRunEnabled && (exactRun == null || !FanpageSheetRunScope.runInScope(db, resolvedSheetScope, exactRun)))
                throw new IllegalStateException("Job is outside the approved Sheet Page scope");
            if (exactRun != null && !Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM facebook_bulk_run_jobs bj
                        JOIN facebook_bulk_runs br ON br.id=bj.bulk_run_id
                        WHERE bj.publishing_job_id=? AND br.id=? AND br.status='RUNNING')
                    """, Boolean.class, job.id(), exactRun))) {
                throw new IllegalStateException("Job is outside the active Facebook bulk pilot");
            }
            Map<String, Object> row = db.queryForMap("""
                    SELECT a.external_account_id, a.workspace_id, p.content, j.facebook_connection_id
                    FROM publishing_jobs j
                    JOIN social_accounts a ON a.id = j.social_account_id
                    JOIN posts p ON p.id = j.post_id
                    WHERE j.id = ?
                    """, job.id());

            // Read all media before any request. Deterministic ordering.
            List<Map<String, Object>> mediaRows = db.queryForList("""
                    SELECT m.id,m.media_type, m.public_url
                    FROM post_media m
                    JOIN publishing_jobs j ON j.post_id = m.post_id
                    WHERE j.id = ?
                    ORDER BY m.display_order ASC, m.id ASC
                    """, job.id());

            if (mediaRows.size() > maxImagesPerPost) {
                throw new IllegalStateException(
                        "Image count " + mediaRows.size()
                                + " exceeds configured publisher limit " + maxImagesPerPost
                );
            }
            if (mediaRows.size() > 10) {
                log.info(
                        "[FANPAGE WORKER] job={} | imageCount={} | configuredMaxImages={}",
                        job.id(),
                        mediaRows.size(),
                        maxImagesPerPost
                );
            }

            List<String> imageUrls = new java.util.ArrayList<>();
            String videoUrl = null;
            String reelUrl = null;
            for (Map<String, Object> media : mediaRows) {
                String type = (String) media.get("media_type");
                String url = (String) media.get("public_url");
                validatePublicImageUrl(url);
                if ("VIDEO".equals(type)) {
                    if (videoUrl != null || mediaRows.size() != 1) {
                        throw new IllegalStateException("Only one VIDEO, without images, is supported");
                    }
                    videoUrl = url;
                } else if ("REEL".equals(type)) {
                    if (reelUrl != null || mediaRows.size() != 1) {
                        throw new IllegalStateException("Only one REEL, without images, is supported");
                    }
                    reelUrl = url;
                } else if ("IMAGE".equals(type)) {
                    imageUrls.add(url);
                } else {
                    throw new IllegalStateException("Unsupported media type: " + type);
                }
            }
            if (company!=null && ((videoUrl!=null && !videoPublishingEnabled && !sheetRunEnabled) || (reelUrl!=null && !reelsPublishingEnabled && !sheetRunEnabled)))
                throw new IllegalStateException("Company video/reel publishing is disabled");
            if (company==null && videoUrl != null && ((isBulkProcessing() && !bulkVideoAllowed()) || (!sheetRunEnabled && !videoPublishingEnabled) || !isLive())) {
                throw new IllegalStateException("Page VIDEO requires enabled LIVE video publishing and, for bulk, an enabled scoped AV pilot with verification");
            }
            if (company==null && reelUrl != null && ((isBulkProcessing() && !bulkReelAllowed()) || (!sheetRunEnabled && !reelsPublishingEnabled) || !isLive())) {
                throw new IllegalStateException("Page REEL requires enabled LIVE reel publishing and, for bulk, an enabled scoped AV pilot with verification");
            }
            // MOCK photo publishing is permitted only against the fixed localhost
            // mock endpoint validated by validateConfiguration().

            String pageId = (String) row.get("external_account_id");
            if (pageId == null || !pageId.matches("[0-9]+")) {
                throw new IllegalStateException("Invalid Facebook Page ID");
            }
            if (exactQueuedJob && !pageId.equals(liveAllowedPageId.trim())) {
                throw new IllegalStateException("Queued LIVE job Page ID does not match the allowlist");
            }
            UUID workspaceId = (UUID) row.get("workspace_id");
            if (workspaceId == null) {
                throw new IllegalStateException("Facebook workspace ID is missing");
            }
            if (company==null && sheetRunEnabled && (!resolvedSheetScope.workspace().equals(workspaceId) || !resolvedSheetScope.allows(pageId)
                    || row.get("facebook_connection_id") == null)) {
                throw new IllegalStateException("Sheet run requires the approved Page and bound Facebook connection");
            }
            String content = (String) row.get("content");
            if (content == null || content.isBlank()) {
                throw new IllegalStateException("Post content must not be empty");
            }

            final String companyMedia=company==null?null:mediaRows.stream()
                .map(m->m.get("id")+":"+m.get("media_type")+":"+m.get("public_url"))
                .collect(java.util.stream.Collectors.joining("\n"));
            final UUID companyBinding=company==null?null:(UUID)row.get("facebook_connection_id");
            if(company!=null)company.verifyClaimedFanpageJob(job.id(),content,companyMedia,companyBinding,pageId);
            String token;
            if (isMock()) {
                token = System.getenv("META_PAGE_TOKEN_" + pageId);
                if (!"mock_test_token".equals(token)) {
                    throw new IllegalStateException("MOCK TEST BLOCKED: Expected mock token");
                }
            } else if (isLive()) {
                UUID boundConnectionId = (UUID) row.get("facebook_connection_id");
                if (boundConnectionId != null) {
                    token = tokenStorage.getPageAccessToken(workspaceId, pageId, boundConnectionId);
                    log.info("[FANPAGE WORKER] job={} | using bound Facebook connection id={}",
                            job.id(), boundConnectionId);
                } else {
                    boolean pageConfigured = liveConnectionPageId != null
                            && !liveConnectionPageId.isBlank();
                    boolean userConfigured = liveConnectionUserId != null
                            && !liveConnectionUserId.isBlank();
                    if (pageConfigured != userConfigured) {
                        throw new IllegalStateException(
                                "FACEBOOK_LIVE_CONNECTION_PAGE_ID and FACEBOOK_LIVE_CONNECTION_USER_ID must be set together");
                    }
                    if (pageConfigured && pageId.equals(liveConnectionPageId.trim())) {
                        token = tokenStorage.getPageAccessToken(
                                workspaceId, pageId, liveConnectionUserId.trim());
                        log.info("[FANPAGE WORKER] job={} | explicit Facebook connection selected for Page={}",
                                job.id(), pageId);
                    } else {
                        // Preserve the known-good LIVE path for all other Pages and for an unset selector.
                        token = tokenStorage.getPageAccessToken(workspaceId, pageId);
                    }
                } // Legacy job with no binding: preserve existing env/legacy selection.
            } else {
                throw new IllegalStateException("Unsupported Facebook publishing mode");
            }
            if (token == null || token.isBlank()) {
                throw new IllegalStateException("Facebook Page access token is missing");
            }

            if(company==null)validateConfiguration(exactQueuedJob);
            else if(!companyReady()||row.get("facebook_connection_id")==null)throw new IllegalStateException("Company Fanpage configuration changed");
            String endpoint;
            String requestBody;
            String accessToken = "&access_token=" + formEncode(token);
            HttpClient http = graphClient(job.id());
            RestClient client = createClient(http);

            if (reelUrl != null) {
                // Do not mark PUBLISHED merely because Meta accepted FINISH.
                // Meta may still encode the Reel asynchronously. No blind retries.
                requireApprovedForPublish(job);
                if(company!=null)company.verifyClaimedFanpageJob(job.id(),content,companyMedia,companyBinding,pageId);
                extendLease(job);
                requestMayHaveBeenSent = true;
                String reelId = publishPageReel(http, client, pageId, token, content, reelUrl, job,
                        ()->{if(company!=null)company.verifyClaimedFanpageJob(job.id(),content,companyMedia,companyBinding,pageId);});
                markNeedsReview(job, "Facebook Reel FINISH accepted (video_id=" + reelId
                        + "); verify status/permalink before completing publication");
                log.info("[FACEBOOK REELS] finish accepted job={} videoId={} needs review", job.id(), reelId);
                return;
            }

            if (videoUrl != null) {
                // Upload/processing is asynchronous at Meta. An upload ID is NOT proof
                // the Page video has become public. Do not mark PUBLISHED here.
                // We intentionally keep the post in NEEDS_REVIEW until actual
                // publication is reconciled via Meta video status/permalink.
                requireApprovedForPublish(job);
                if(company!=null)company.verifyClaimedFanpageJob(job.id(),content,companyMedia,companyBinding,pageId);
                extendLease(job);
                requestMayHaveBeenSent = true;
                JdkClientHttpRequestFactory videoFactory = new JdkClientHttpRequestFactory(
                        http);
                videoFactory.setReadTimeout(Duration.ofSeconds(90));
                RestClient videoClient = RestClient.builder().baseUrl(VIDEO_LIVE_URL)
                        .requestFactory(videoFactory).build();
                String body = "file_url=" + formEncode(videoUrl)
                        + "&description=" + formEncode(content) + "&published=true" + accessToken;
                JsonNode response = sendMetaPost(videoClient, pageId, "/videos", body);
                String videoId = response.path("id").asText("");
                if (!videoId.matches("[0-9]+")) {
                    throw new IllegalStateException("Page video upload returned no numeric ID");
                }
                // No blind retry after a request has reached Meta.
                markNeedsReview(job, "Video uploaded to Meta (id=" + videoId
                        + "); check processing and public permalink before confirming publication");
                log.info("[FANPAGE VIDEO] upload accepted; job={} videoId={} needs review", job.id(), videoId);
                return;
            }

            if (imageUrls.isEmpty()) {
                endpoint = "/feed";
                requestBody = "message=" + formEncode(content) + accessToken;
            } else if (imageUrls.size() == 1) {
                // Preserve the previously LIVE-tested single-image behavior.
                endpoint = "/photos";
                requestBody = "caption=" + formEncode(content)
                        + "&url=" + formEncode(imageUrls.getFirst())
                        + "&published=true" + accessToken;
            } else {
                // Upload as unpublished Page photos. Only the final /feed request
                // publishes the multi-photo post to the Page timeline.
                List<String> photoIds = new java.util.ArrayList<>();
                for (int imageIndex = 0; imageIndex < imageUrls.size(); imageIndex++) {
                    String url = imageUrls.get(imageIndex);
                    // Persist intent before the network request; never assume an
                    // interrupted request failed or can safely be repeated.
                    recordUploadStarted(job, imageIndex + 1, url);
                    extendLease(job);
                    log.info("[FANPAGE WORKER] job={} uploading image {}/{}",
                            job.id(), imageIndex + 1, imageUrls.size());
                    String uploadBody = "url=" + formEncode(url)
                            + "&published=false" + accessToken;
                    // Any network attempt may have reached Meta. Never blindly retry.
                    requireApprovedForPublish(job);
                    if(company!=null)company.verifyClaimedFanpageJob(job.id(),content,companyMedia,companyBinding,pageId);
                    requestMayHaveBeenSent = true;
                    JsonNode uploaded = sendMetaPost(client, pageId, "/photos", uploadBody);
                    String photoId = uploaded.path("id").asText();
                    if (photoId.isBlank()) {
                        throw new IllegalStateException("Meta photo upload returned no photo id");
                    }
                    recordUploadSucceeded(job, imageIndex + 1, photoId);
                    photoIds.add(photoId);
                    log.info("[FANPAGE WORKER] job={} uploaded image {}/{}",
                            job.id(), imageIndex + 1, imageUrls.size());
                }

                endpoint = "/feed";
                StringBuilder feedBody = new StringBuilder("message=")
                        .append(formEncode(content));
                for (int i = 0; i < photoIds.size(); i++) {
                    String attached = json.writeValueAsString(Map.of("media_fbid", photoIds.get(i)));
                    feedBody.append("&attached_media[").append(i).append("]=")
                            .append(formEncode(attached));
                }
                requestBody = feedBody.append(accessToken).toString();
            }

            if (imageUrls.size() > 1) {
                recordFeedStarted(job);
                extendLease(job);
            }
            // Final preflight before the public publishing request.
            requireApprovedForPublish(job);
            if(company!=null)company.verifyClaimedFanpageJob(job.id(),content,companyMedia,companyBinding,pageId);
            requestMayHaveBeenSent = true;
            JsonNode result = sendMetaPost(client, pageId, endpoint, requestBody);
            String photoId = result.path("id").asText();
            String postId = result.path("post_id").asText();
            String externalId = imageUrls.size() == 1
                    ? (postId.isBlank() ? photoId : postId)
                    : photoId;
            if (externalId.isBlank()) {
                throw new IllegalStateException("Meta response did not include a publication id");
            }
            String publishedUrl = imageUrls.size() == 1 && postId.isBlank()
                    ? "https://www.facebook.com/photo.php?fbid=" + photoId
                    : "https://www.facebook.com/" + externalId;
            if (imageUrls.size() > 1) {
                recordFeedSucceeded(job, externalId);
            }
            markPublished(job, externalId, publishedUrl);
            log.info("[FANPAGE WORKER] Published job={} | images={}", job.id(), imageUrls.size());
        } catch (Exception e) {
            // Do not persist raw Meta responses: they may contain sensitive data.
            String message = safeError(e, requestMayHaveBeenSent);
            if (requestMayHaveBeenSent) {
                markNeedsReview(job, UNKNOWN_OUTCOME + " Cause: " + message);
                log.warn("[FANPAGE WORKER] Job={} NEEDS_REVIEW", job.id());
            } else {
                markFailed(job, message);
                log.warn("[FANPAGE WORKER] Job={} FAILED: {}", job.id(), message);
            }
        }
    }

    // Reconcile only after an additional grace period. Never automatically retry LIVE.
    // A stale worker must not be allowed to overwrite the reconciled state.
    private void reconcileAbandonedJobs() {
        if (!isLive()) return;
        transactions.executeWithoutResult(tx -> {
            UUID exactRun = pilotRun();
            List<Map<String, Object>> abandoned = db.queryForList("""
                    SELECT j.id, j.attempt_count FROM publishing_jobs j
                    JOIN social_accounts a ON a.id=j.social_account_id
                    WHERE a.platform='FACEBOOK_PAGE' AND j.status = 'PROCESSING'
                      AND NOT EXISTS(SELECT 1 FROM company_sheet_dispatch_jobs m WHERE m.job_id=j.id)
                      AND j.locked_until < NOW() - INTERVAL '5 minutes'
                      AND j.external_post_id IS NULL
                      AND (CAST(? AS uuid) IS NULL OR EXISTS (
                        SELECT 1 FROM facebook_bulk_run_jobs bj
                        WHERE bj.publishing_job_id=j.id AND bj.bulk_run_id=?))
                      AND (NOT CAST(? AS boolean) OR EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b
                        JOIN fanpage_pilot_control g ON g.run_id=b.bulk_run_id AND g.workspace_id=a.workspace_id
                        WHERE b.publishing_job_id=j.id))
                    FOR UPDATE OF j SKIP LOCKED
                    """, exactRun, exactRun, sheetRunEnabled);
            for (Map<String, Object> row : abandoned) {
                UUID id = (UUID) row.get("id");
                int attempt = ((Number) row.get("attempt_count")).intValue();
                int changed = db.update("""
                        UPDATE publishing_jobs SET status='NEEDS_REVIEW',
                            last_error='Lease expired; Meta outcome requires manual review',
                            locked_until=NULL, next_retry_at=NULL
                        WHERE id=? AND status='PROCESSING' AND attempt_count=?
                        """, id, attempt);
                if (changed == 1) {
                    db.update("""
                            UPDATE publishing_attempts SET status='UNKNOWN',
                                error_message='Worker lease expired; outcome unknown',
                                finished_at=NOW()
                            WHERE publishing_job_id=? AND attempt_number=?
                              AND status='PROCESSING'
                            """, id, attempt);
                    log.warn("[FANPAGE WORKER] Abandoned job={} moved to NEEDS_REVIEW", id);
                }
            }
        });
    }

    private void extendLease(ClaimedJob job) {
        int updated = db.update("""
                UPDATE publishing_jobs
                SET locked_until = NOW() + INTERVAL '10 minutes'
                WHERE id=? AND attempt_count=? AND status='PROCESSING'
                """, job.id(), job.attempt());
        requireOneUpdate(updated, "publishing_jobs lease");
    }

    private void recordUploadStarted(ClaimedJob job, int position, String url) {
        db.update("""
                INSERT INTO facebook_photo_upload_progress
                    (publishing_job_id, attempt_number, image_position, image_url, status)
                VALUES (?, ?, ?, ?, 'REQUEST_STARTED')
                ON CONFLICT (publishing_job_id, attempt_number, image_position)
                DO NOTHING
                """, job.id(), job.attempt(), position, url);
    }

    private void recordUploadSucceeded(ClaimedJob job, int position, String photoId) {
        int changed = db.update("""
                UPDATE facebook_photo_upload_progress
                SET status='UPLOADED', meta_photo_id=?, updated_at=NOW()
                WHERE publishing_job_id=? AND attempt_number=? AND image_position=?
                  AND status='REQUEST_STARTED'
                """, photoId, job.id(), job.attempt(), position);
        requireOneUpdate(changed, "facebook_photo_upload_progress");
    }

    private void recordFeedStarted(ClaimedJob job) {
        db.update("""
                INSERT INTO facebook_feed_publish_progress
                    (publishing_job_id, attempt_number, status)
                VALUES (?, ?, 'REQUEST_STARTED')
                """, job.id(), job.attempt());
    }

    private void recordFeedSucceeded(ClaimedJob job, String postId) {
        int changed = db.update("""
                UPDATE facebook_feed_publish_progress
                SET status='CONFIRMED', meta_post_id=?, updated_at=NOW()
                WHERE publishing_job_id=? AND attempt_number=?
                  AND status='REQUEST_STARTED'
                """, postId, job.id(), job.attempt());
        requireOneUpdate(changed, "facebook_feed_publish_progress");
    }

    private String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Meta Page Reels hosted-video flow: START, CDN upload, FINISH.
     * Uses a dedicated media type REEL, never VIDEO/IMAGE, and never marks the
     * publishing job PUBLISHED before external verification. A network error
     * after START is an ambiguous outcome and requires manual reconciliation.
     */
    private String publishPageReel(HttpClient http, RestClient client, String pageId, String token,
                                   String description, String publicVideoUrl, ClaimedJob job, Runnable beforeRequest)
            throws Exception {
        // Restrict CDN sources to the same configured trusted Cloudinary host.
        URI source = URI.create(publicVideoUrl);
        if (!"https".equalsIgnoreCase(source.getScheme())
                || !"res.cloudinary.com".equalsIgnoreCase(source.getHost())
                || source.getPort() != -1 || source.getUserInfo() != null
                || source.getFragment() != null) {
            throw new IllegalArgumentException("REEL requires a public Cloudinary HTTPS video URL");
        }
        String auth = "&access_token=" + formEncode(token);
        requireApprovedForPublish(job);
        beforeRequest.run();
        JsonNode started = sendMetaPost(client, pageId, "/video_reels", "upload_phase=start" + auth);
        String videoId = started.path("video_id").asText("");
        if (!videoId.matches("[0-9]+")) {
            throw new IllegalStateException("Reels START did not return a numeric video_id");
        }
        // Persist the Meta identity before any further external request.
        // A worker crash after START must never erase the Reel identity.
        db.update("""
                INSERT INTO facebook_reel_publications
                    (publishing_job_id, attempt_number, meta_video_id, phase, updated_at)
                VALUES (?, ?, ?, 'START_ACCEPTED', NOW())
                """, job.id(), job.attempt(), videoId);
        log.info("[FACEBOOK REELS] START accepted job={} videoId={}", job.id(), videoId);
        extendLease(job);
        requireApprovedForPublish(job);
        beforeRequest.run();
        java.net.http.HttpRequest upload = java.net.http.HttpRequest.newBuilder(
                        URI.create("https://rupload.facebook.com/video-upload/" + graphVersion + "/" + videoId))
                .timeout(Duration.ofSeconds(120))
                .header("Authorization", "OAuth " + token)
                .header("file_url", publicVideoUrl)
                .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                .build();
        java.net.http.HttpResponse<String> uploaded = http.send(upload, java.net.http.HttpResponse.BodyHandlers.ofString());
        if (uploaded.statusCode() / 100 != 2) {
            throw new IllegalStateException("Reels upload failed HTTP " + uploaded.statusCode()
                    + " for video_id=" + videoId + "; reconcile before retrying");
        }
        db.update("""
                UPDATE facebook_reel_publications SET phase='UPLOAD_ACCEPTED', updated_at=NOW()
                WHERE publishing_job_id=? AND attempt_number=? AND meta_video_id=?
                """, job.id(), job.attempt(), videoId);
        log.info("[FACEBOOK REELS] upload accepted job={} videoId={}", job.id(), videoId);
        extendLease(job);
        requireApprovedForPublish(job);
        String finish = "upload_phase=finish&video_id=" + formEncode(videoId)
                + "&video_state=PUBLISHED&description=" + formEncode(description) + auth;
        beforeRequest.run();
        JsonNode finished = sendMetaPost(client, pageId, "/video_reels", finish);
        if (finished.has("success") && !finished.path("success").asBoolean(false)) {
            throw new IllegalStateException("Reels FINISH returned success=false for video_id=" + videoId);
        }
        db.update("""
                UPDATE facebook_reel_publications
                SET phase='FINISH_ACCEPTED', updated_at=NOW()
                WHERE publishing_job_id=? AND attempt_number=? AND meta_video_id=?
                """, job.id(), job.attempt(), videoId);
        return videoId;
    }

    private JsonNode sendMetaPost(RestClient client, String pageId, String endpoint, String requestBody)
            throws java.io.IOException {
        String body = client.post()
                .uri("/" + graphVersion + "/" + pageId + endpoint)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(requestBody)
                .retrieve()
                .body(String.class);
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("Meta API returned an empty response");
        }
        return json.readTree(body);
    }

    /**
     * Validate media URL before any publishing request is sent.
     */
    private void validatePublicImageUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("IMAGE requires a public HTTPS URL");
        }
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getPort() != -1
                    || uri.getFragment() != null) {
                throw new IllegalStateException("Invalid public HTTPS image URL");
            }
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            if (host.equals("localhost") || host.endsWith(".localhost")
                    || host.endsWith(".local") || host.endsWith(".internal")) {
                throw new IllegalStateException("Private image URL is not supported");
            }
            // Reject literal IP addresses; public DNS names are expected.
            if (host.matches("[0-9.]+") || host.contains(":")) {
                throw new IllegalStateException("Use a public DNS hostname for images");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid image URL");
        }
    }

    private String safeError(
            Exception error,
            boolean requestMayHaveBeenSent
    ) {

        if (requestMayHaveBeenSent) {
            return error.getClass().getSimpleName();
        }

        if (error instanceof IllegalStateException
                || error instanceof IllegalArgumentException) {

            String message = error.getMessage();

            if (message != null && !message.isBlank()) {
                return message.length() > 1500
                        ? message.substring(0, 1500)
                        : message;
            }
        }

        return error.getClass().getSimpleName();
    }

    private void markPublished(
            ClaimedJob job,
            String externalId,
            String publishedUrl
    ) {

        transactions.executeWithoutResult(status -> {

            int updated = db.update("""
                            UPDATE publishing_jobs
                            SET status = 'PUBLISHED',
                                external_post_id = ?,
                                published_url = ?,
                                published_at = NOW(),
                                last_error = NULL,
                                next_retry_at = NULL,
                                locked_until = NULL
                            WHERE id = ?
                              AND status = 'PROCESSING'
                              AND attempt_count = ?
                            """,
                    externalId,
                    publishedUrl,
                    job.id(),
                    job.attempt()
            );

            requireOneUpdate(updated, "publishing_jobs");

            int attemptsUpdated = db.update("""
                            UPDATE publishing_attempts
                            SET status = 'SUCCESS',
                                error_message = NULL,
                                finished_at = NOW()
                            WHERE publishing_job_id = ?
                              AND attempt_number = ?
                              AND status = 'PROCESSING'
                            """,
                    job.id(),
                    job.attempt()
            );

            requireOneUpdate(
                    attemptsUpdated,
                    "publishing_attempts"
            );
            // Excel Auto Plan One/Bulk transitions imported rows to
            // AUTO_SCHEDULED before the Facebook Worker publishes them.
            // Synchronize Excel with the authoritative published Job values.
            int excelRowsUpdated = db.update("""
                    UPDATE excel_import_rows e
                    SET processing_status = 'PUBLISHED',
                        published_at = j.published_at,
                        published_url = j.published_url
                    FROM publishing_jobs j
                    WHERE j.id = ?
                      AND j.post_id = e.post_id
                      AND j.status = 'PUBLISHED'
                      AND e.processing_status IN (
                          'IMPORTED', 'AUTO_SCHEDULED', 'PUBLISHED'
                      )
                    """, job.id());

            // A regular post may have no linked Excel row, so 0 is allowed.
            if (excelRowsUpdated > 0) {
                log.info("[EXCEL TRACKING] Synced {} row(s) for published job={}",
                        excelRowsUpdated, job.id());
            }

            // Complete the parent bulk run in the same transaction as the
            // successful publication and Excel synchronization.
            completeBulkRunIfAllPublished(job.id());
            requestImmediateWritebackAfterCommit(job.id());
        });
    }

    /**
     * A Sheet failure must never roll back a public post or enter the publish retry path.
     */
    private void requestImmediateWritebackAfterCommit(UUID jobId) {
        if (!isLive() || confirmedLinkSync == null) return;
        try {
            var sync = confirmedLinkSync.getIfAvailable();
            if (sync != null) sync.syncPublishedFanpageJobAfterCommit(jobId);
        } catch (RuntimeException failure) {
            log.warn("[FANPAGE WRITEBACK] Cannot register immediate sync job={} cause={}",
                    jobId, failure.getClass().getSimpleName());
        }
    }

    /**
     * Finalize a RUNNING bulk run only when all of its linked jobs are
     * PUBLISHED. Locking the parent row serializes concurrent workers:
     * the last finishing worker checks the committed result of earlier ones.
     * <p>
     * Called only inside the markPublished TransactionTemplate transaction.
     * Non-bulk jobs are unaffected.
     */
    private void completeBulkRunIfAllPublished(UUID publishedJobId) {
        List<UUID> runIds = db.query("""
                        SELECT br.id
                        FROM facebook_bulk_runs br
                        JOIN facebook_bulk_run_jobs bj
                          ON bj.bulk_run_id = br.id
                        WHERE bj.publishing_job_id = ?
                          AND br.status = 'RUNNING'
                        ORDER BY br.id
                        FOR UPDATE OF br
                        """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                publishedJobId
        );

        for (UUID runId : runIds) {
            int completed = db.update("""
                    UPDATE facebook_bulk_runs br
                    SET status = 'COMPLETED',
                        finished_at = NOW()
                    WHERE br.id = ?
                      AND br.status = 'RUNNING'
                      AND EXISTS (
                          SELECT 1
                          FROM facebook_bulk_run_jobs bj
                          WHERE bj.bulk_run_id = br.id
                      )
                      AND NOT EXISTS (
                          SELECT 1
                          FROM facebook_bulk_run_jobs bj
                          JOIN publishing_jobs j
                            ON j.id = bj.publishing_job_id
                          WHERE bj.bulk_run_id = br.id
                            AND j.status IS DISTINCT FROM 'PUBLISHED'
                      )
                    """, runId);

            if (completed == 1) {
                log.info("[FACEBOOK BULK] Completed run={} after published job={}",
                        runId, publishedJobId);
            }
        }
    }

    private void markFailed(
            ClaimedJob job,
            String message
    ) {

        transactions.executeWithoutResult(status -> {

            int updated = db.update("""
                            UPDATE publishing_jobs
                            SET status = 'FAILED',
                                last_error = ?,
                                next_retry_at = CASE
                                    WHEN attempt_count < ?
                                        THEN NOW() + INTERVAL '10 minutes'
                                    ELSE NULL
                                END,
                                locked_until = NULL
                            WHERE id = ?
                              AND status = 'PROCESSING'
                              AND attempt_count = ?
                            """,
                    message,
                    MAX_ATTEMPTS,
                    job.id(),
                    job.attempt()
            );

            requireOneUpdate(updated, "publishing_jobs");

            int attemptsUpdated = db.update("""
                            UPDATE publishing_attempts
                            SET status = 'FAILED',
                                error_message = ?,
                                finished_at = NOW()
                            WHERE publishing_job_id = ?
                              AND attempt_number = ?
                              AND status = 'PROCESSING'
                            """,
                    message,
                    job.id(),
                    job.attempt()
            );

            requireOneUpdate(
                    attemptsUpdated,
                    "publishing_attempts"
            );
        });
    }

    private void markNeedsReview(
            ClaimedJob job,
            String message
    ) {

        transactions.executeWithoutResult(status -> {

            int updated = db.update("""
                            UPDATE publishing_jobs
                            SET status = 'NEEDS_REVIEW',
                                last_error = ?,
                                next_retry_at = NULL,
                                locked_until = NULL
                            WHERE id = ?
                              AND status = 'PROCESSING'
                              AND attempt_count = ?
                            """,
                    message,
                    job.id(),
                    job.attempt()
            );

            requireOneUpdate(updated, "publishing_jobs");

            int attemptsUpdated = db.update("""
                            UPDATE publishing_attempts
                            SET status = 'UNKNOWN',
                                error_message = ?,
                                finished_at = NOW()
                            WHERE publishing_job_id = ?
                              AND attempt_number = ?
                              AND status = 'PROCESSING'
                            """,
                    message,
                    job.id(),
                    job.attempt()
            );

            requireOneUpdate(
                    attemptsUpdated,
                    "publishing_attempts"
            );
        });
    }

    private void requireOneUpdate(
            int updated,
            String table
    ) {

        if (updated != 1) {
            throw new IllegalStateException(
                    "Unexpected update count for "
                            + table
                            + ": "
                            + updated
            );
        }
    }
}
