package com.socialhub.threads;

import com.socialhub.automation.ratelimit.PublishingClaimGuard;
import com.socialhub.googlesheets.company.CompanySheetDispatchGuard;
import com.socialhub.media.drive.DriveThreadsImportRules;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ThreadsPublishingService {
    private static final String GRAPH_BASE = "https://graph.threads.net/v1.0/";

    // Meta can report FINISHED for a child before its carousel association is visible.
    // Bounded delays only apply to the parent container; never retry threads_publish.
    private static final long CAROUSEL_CHILD_SETTLE_MS = 3000L;
    private static final int CAROUSEL_PARENT_MAX_ATTEMPTS = 3;
    static final String SAFE_CONTAINER_FAILURE = "THREADS_PRE_PUBLISH_TRANSIENT: ";

    static final class ThreadsApiException extends IllegalStateException {
        private final String endpoint;
        private final int httpStatus;
        private final String code;
        private final String subcode;

        ThreadsApiException(String endpoint, int httpStatus, String code, String subcode) {
            super("Threads API failed at " + endpoint + " with HTTP " + httpStatus + ", code=" + code + ", subcode=" + subcode);
            this.endpoint = endpoint;
            this.httpStatus = httpStatus;
            this.code = code;
            this.subcode = subcode;
        }
    }

    // Existing bounded retry for a definite carousel child propagation rejection.
    static boolean isCarouselChildPropagationError(Exception ex) {
        return ex instanceof ThreadsApiException api && api.endpoint.endsWith("/threads") && api.httpStatus == 400 && "100".equals(api.code) && "4279004".equals(api.subcode);
    }

    // Only container creation, never /threads_publish. A timeout can leave an
    // unused container, but this code has not submitted a public publish request.
    static boolean isTransientContainerFailure(Exception ex) {
        return ex instanceof java.net.http.HttpTimeoutException
                || (ex instanceof ThreadsApiException api
                && api.endpoint.endsWith("/threads")
                && !ThreadsAccountHealth.activityRestricted(api.httpStatus, api.subcode)
                && (api.httpStatus == 500 || api.httpStatus == 502
                || api.httpStatus == 503 || api.httpStatus == 504));
    }

    // A definite activity restriction before the final publish request is a failed
    // attempt, not an ambiguous publication. Never use this as retry authorization.
    static boolean restrictionBeforePublish(boolean requestStarted, boolean publishStarted, Exception ex) {
        return requestStarted && !publishStarted && ex instanceof ThreadsApiException api
                && ThreadsAccountHealth.activityRestricted(api.httpStatus, api.subcode);
    }

    static boolean isSafeSheetContainerFailure(boolean sheetRun, boolean requestStarted,
                                               boolean publishStarted, Exception ex) {
        return sheetRun && requestStarted && !publishStarted
                && isTransientContainerFailure(ex);
    }

    static boolean shouldRetryCarouselParent(Exception ex, boolean sheetRun, boolean transientRetried, int parentTry) {
        return parentTry < CAROUSEL_PARENT_MAX_ATTEMPTS
                && (isCarouselChildPropagationError(ex)
                || (sheetRun && !transientRetried && isTransientContainerFailure(ex)));
    }

    @Value("${app.threads.sheet-pilot.enabled:false}")
    private boolean sheetDependencyEnabled;

    record SheetSnapshot(UUID importId, UUID connectionId, int row,
                         String rowHash, UUID accountId, String content, String mediaHash) {
    }

    private static final String SHEET_SNAPSHOT_SQL = """
            AND EXISTS (SELECT 1 FROM excel_import_rows er JOIN excel_imports ei ON ei.id=er.import_id
                          JOIN google_sheet_import_links il ON il.import_id=ei.id AND il.workspace_id=ei.workspace_id
                          JOIN google_sheet_connections gc ON gc.id=il.connection_id AND gc.workspace_id=ei.workspace_id
                          WHERE er.post_id=p.id AND ei.id=CAST(? AS uuid) AND ei.workspace_id=p.workspace_id
                            AND il.connection_id=CAST(? AS uuid) AND il.enabled=TRUE AND (gc.writeback_enabled OR (gc.threads_isolated AND NOT gc.writeback_enabled AND gc.sync_status='SYNCED'))
                            AND (er.processing_status IS NULL OR er.processing_status NOT LIKE 'SKIPPED_%'))
            AND j.social_account_id=CAST(? AS uuid) AND p.content=?
            AND COALESCE((SELECT string_agg(m.id::text || ':' || m.media_type || ':' || m.public_url, chr(10) ORDER BY m.display_order,m.id) FROM post_media m WHERE m.post_id=p.id),'')=?
            AND a.token_expires_at>now()
            AND EXISTS (SELECT 1 FROM google_sheet_staged_rows s JOIN google_sheet_connections gc ON gc.id=s.connection_id AND gc.workspace_id=p.workspace_id
                        WHERE s.connection_id=CAST(? AS uuid)
                        AND s.source_row_number=? AND s.present_in_sheet=TRUE AND s.row_hash=?
                        AND (gc.threads_isolated OR (COALESCE(btrim(s.source_published_url),'')='' AND s.publish_eligible=TRUE)) AND s.content=p.content
                        AND public.drive_media_sheet_matches(p.id,ARRAY(SELECT btrim(replace(u.url,chr(13),''))
                                FROM unnest(string_to_array(concat_ws(chr(10),s.image_1,s.image_2),chr(10)))
                                     WITH ORDINALITY AS u(url,pos)
                                WHERE NULLIF(btrim(replace(u.url,chr(13),'')),'') IS NOT NULL
                                ORDER BY u.pos)))
            AND NOT EXISTS (SELECT 1 FROM publishing_jobs other JOIN social_accounts oa ON oa.id=other.social_account_id
                  JOIN posts op ON op.id=other.post_id WHERE other.id<>j.id AND oa.platform='THREADS'
                  AND op.workspace_id=p.workspace_id AND op.content=p.content)
            AND NOT EXISTS (SELECT 1 FROM publishing_jobs active WHERE active.id<>j.id AND active.social_account_id=a.id
                  AND active.status IN ('PROCESSING','NEEDS_REVIEW'))
            AND NOT EXISTS (SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)
            """;

    private static Object[] dependencyArgs(SheetSnapshot d) {
        return new Object[]{d.importId(), d.connectionId(), d.accountId(), d.content(), d.mediaHash(),
                d.connectionId(), d.row(), d.rowHash()};
    }

    private static Object[] append(Object[] first, Object[] second) {
        Object[] all = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, all, first.length, second.length);
        return all;
    }

    // Package-private: only the registered-sheet controller can invoke this path.
    ThreadsPublishingController.Result publishFromIndependentSheet(UUID jobId, SheetSnapshot dependency) {
        if (!manualPublishingEnabled || !sheetDependencyEnabled || dependency == null)
            throw new ApiException(HttpStatus.CONFLICT, "Independent Threads sheet pilot is disabled");
        return publishInternal(jobId, true, dependency);
    }

    private void requireSheetSnapshot(UUID jobId, int attempt, SheetSnapshot dependency) {
        if (dependency == null) return;
        Boolean valid = db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
                  JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=p.workspace_id
                  WHERE j.id=? AND j.attempt_count=? AND j.status='PROCESSING'
                    AND a.platform='THREADS' AND a.status='CONNECTED' AND p.approval_status='APPROVED'
                    AND p.status IN ('READY','SCHEDULED')
                """ + SHEET_SNAPSHOT_SQL + ")", Boolean.class, append(new Object[]{jobId, attempt}, dependencyArgs(dependency)));
        if (!Boolean.TRUE.equals(valid))
            throw new IllegalStateException("Sheet mapping or approved snapshot changed; no Threads publish");
    }

    @Value("${app.threads.sheet-auto.enabled:false}")
    private boolean sheetAutoEnabled;

    // Only the scoped Sheet worker calls this. The SQL claim checks the persisted run,
    // immutable snapshot, due time and all existing approval/admission gates atomically.
    ThreadsPublishingController.Result publishScheduledSheet(UUID jobId, SheetSnapshot dependency, UUID runId) {
        if (!sheetAutoEnabled || dependency == null || runId == null)
            throw new ApiException(HttpStatus.CONFLICT, "Threads sheet automation is disabled");
        return publishInternal(jobId, true, dependency, runId);
    }

    private record Claim(UUID jobId, int attempt, UUID accountId, String text, String topic,
                         CompanyThreadsLongText.Part part, ThreadsAppAvailability.ClaimGate appGate) {
    }

    public record MediaItem(UUID id, String publicUrl, String sourceType) {
        String mediaType() {
            return normalizeMediaType(sourceType);
        }
    }

    @Value("${app.threads.publisher-batch-size:3}")
    private int batchSize;

    @Value("${app.threads.manual-publishing-enabled:false}")
    private boolean manualPublishingEnabled;

    // Bounded read-only propagation guard for code=24/subcode=4279009.
    @Value("${app.threads.publish-settle-ms:15000}")
    private long publishSettleMs;

    @Value("${app.threads.token-key:}")
    private String tokenKey;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccessService access;
    private final SocialAccountRepository accounts;
    private final ObjectMapper json;

    private final ThreadsEgressRoutes routes;
    private final ThreadsAppRegistry apps;
    private final ThreadsAppAvailability availability;

    /**
     * Scheduler and manual endpoints share the same atomic claim and publish path.
     */
    public int processDueBatch() {
        int count = 0;
        for (int i = 0; i < Math.max(0, Math.min(batchSize, 20)); i++) {
            var gate = availability.claimGate();
            var due = db.query("""
                    SELECT j.id FROM publishing_jobs j
                    JOIN social_accounts a ON a.id=j.social_account_id
                    JOIN posts p ON p.id=j.post_id
                    WHERE j.status='PENDING'
                      AND NOT EXISTS (SELECT 1 FROM threads_sheet_auto_jobs sj WHERE sj.job_id=j.id)
                      AND NOT EXISTS (SELECT 1 FROM company_sheet_draft_rows cd WHERE cd.post_id=p.id)
                      AND a.platform='THREADS' AND a.status='CONNECTED'
                      AND a.token_expires_at>now() AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
                      AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                          AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                      AND a.workspace_id=p.workspace_id
                      AND p.status IN ('READY','SCHEDULED')
                      AND p.approval_status='APPROVED'
                      AND (
                          (j.attempt_count=0
                              AND j.external_post_id IS NULL
                              AND j.published_at IS NULL
                              AND j.published_url IS NULL)
                          OR (
                              j.attempt_count BETWEEN 1 AND 2
                              AND j.external_post_id IS NULL
                              AND j.published_at IS NULL
                              AND j.published_url IS NULL
                              AND EXISTS (
                                  SELECT 1 FROM publishing_reviews r
                                  WHERE r.publishing_job_id=j.id
                                    AND r.attempt_number=j.attempt_count
                                    AND r.decision='CONFIRM_NOT_PUBLISHED'
                                    AND NULLIF(BTRIM(r.evidence),'') IS NOT NULL
                                    AND NULLIF(BTRIM(r.note),'') IS NOT NULL
                              )
                          )
                      )
                      AND COALESCE(j.scheduled_at,j.created_at)<=NOW()
                      AND NOT EXISTS (SELECT 1 FROM post_media m WHERE m.post_id=p.id
                          AND (m.public_url IS NULL OR btrim(m.public_url)=''
                               OR m.media_type IS NULL OR m.media_type NOT IN ('IMAGE','VIDEO','REEL')
                               OR (m.media_type='IMAGE' AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$')
                               OR (m.media_type IN ('VIDEO','REEL') AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$')))
                      AND (SELECT COUNT(*) FROM post_media m WHERE m.post_id=p.id) <= 20
                      AND (NOT EXISTS (SELECT 1 FROM post_media rm WHERE rm.post_id=p.id AND rm.media_type='REEL')
                           OR (SELECT COUNT(*) FROM post_media rm WHERE rm.post_id=p.id)=1)
                      AND (
                          NOT EXISTS (SELECT 1 FROM post_media vm WHERE vm.post_id=p.id AND vm.media_type IN ('VIDEO','REEL'))
                          OR (SELECT COUNT(*) FROM post_media vm WHERE vm.post_id=p.id) = 1
                      )
                      AND (NOT EXISTS (SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)
                           OR EXISTS (SELECT 1 FROM campaign_jobs cj JOIN campaigns c ON c.id=cj.campaign_id
                                      WHERE cj.publishing_job_id=j.id AND c.status='RUNNING'))
                    ORDER BY j.scheduled_at,j.created_at LIMIT 1
                    """.replace("AND a.token_expires_at>now()", gate.sql() + " AND a.token_expires_at>now()"),
                    (rs, n) -> rs.getObject(1, UUID.class), gate.args());
            if (due.isEmpty()) break;
            ThreadsPublishingController.Result result;
            try { result = publishDue(due.getFirst()); }
            catch (ApiException e) {
                if (e.status == HttpStatus.CONFLICT && ThreadsAppAvailability.HOLD.equals(e.getMessage())) break;
                throw e;
            }
            if (result == null) break;
            count++;
        }
        return count;
    }

    public ThreadsPublishingController.Result publishNow(UUID jobId) {
        if (!manualPublishingEnabled) {
            throw new ApiException(HttpStatus.CONFLICT, "Manual Threads publishing is disabled");
        }
        return publishInternal(jobId, true);
    }

    /**
     * Queue-only, exact-ID entry point. No web endpoint exposes this operation.
     * The caller must explicitly enable the separately gated Phase 2C LIVE path.
     * The existing atomic UPDATE in publishInternal remains the final eligibility guard.
     */
    public ThreadsPublishingController.Result publishQueuedJob(UUID jobId) {
        if (jobId == null) {
            throw new IllegalArgumentException("Queue jobId is required");
        }
        return publishInternal(jobId, false);
    }

    private ThreadsPublishingController.Result publishDue(UUID jobId) {
        return publishInternal(jobId, false);
    }

    private ThreadsPublishingController.Result publishInternal(UUID jobId, boolean requireAdmin) {
        return publishInternal(jobId, requireAdmin, null);
    }

    private ThreadsPublishingController.Result publishInternal(UUID jobId, boolean requireAdmin, SheetSnapshot dependency) {
        return publishInternal(jobId, requireAdmin, dependency, null);
    }

    /**
     * Internal company dispatcher only. No REST endpoint; persisted mapping and live Sheet checks are mandatory.
     */
    public ThreadsPublishingController.Result publishCompanySheet(UUID jobId, CompanySheetDispatchGuard guard) {
        if (guard == null || !guard.enabled())
            throw new ApiException(HttpStatus.CONFLICT, "Company dispatcher disabled");
        guard.verifyJob(jobId);
        return publishInternal(jobId, true, null, null, guard);
    }

    /**
     * Read the account's actual Meta publishing quota; never infer it from a local cap.
     */
    public boolean companyQuotaAvailable(UUID workspace, UUID accountId) {

        access.admin(workspace);
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM social_accounts WHERE id=? AND workspace_id=? AND platform='THREADS'
                  AND status='CONNECTED' AND token_expires_at>now() AND external_account_id ~ '^[0-9]+$'
                  AND nullif(btrim(access_token_encrypted),'') IS NOT NULL
                  AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=social_accounts.id
                    AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')))
                """, Boolean.class, accountId, workspace))) return false;
        try {
            SocialAccount a = accounts.findById(accountId).orElseThrow();
            if (!availability.allows(a) || !availability.eligibleForAllocation(workspace,accountId)) return false;
            if (a.tokenExpiresAt == null || !a.tokenExpiresAt.isAfter(OffsetDateTime.now()) || !a.externalAccountId.matches("[0-9]+"))
                return false;
            var request = HttpRequest.newBuilder(URI.create(GRAPH_BASE + a.externalAccountId + "/threads_publishing_limit?fields=quota_usage,config"))
                    .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + decrypt(a.accessTokenEncrypted)).GET().build();
            var response = routes.forAccount(accountId).send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                JsonNode error = null;
                try {
                    error = json.readTree(response.body());
                } catch (Exception ignored) { /* Keep the original fail-closed behavior. */ }
                log.warn("[COMPANY THREADS QUOTA] accountId={} reason=HTTP_ERROR http={} code={} subcode={}",
                        accountId, response.statusCode(),
                        providerErrorNumber(error == null ? null : error.path("error").path("code")),
                        providerErrorNumber(error == null ? null : error.path("error").path("error_subcode")));
                ThreadsAccountHealth.rejected(db, accountId, a.lastConnectedAt, a.accessTokenEncrypted, response.statusCode(),
                        providerErrorNumber(error == null ? null : error.path("error").path("code")),
                        providerErrorNumber(error == null ? null : error.path("error").path("error_subcode")));
                return false;
            }
            JsonNode quota = json.readTree(response.body());
            boolean available = companyQuotaHasRoom(quota);
            if (!available) {
                JsonNode data = quota == null ? null : quota.path("data");
                JsonNode entry = data != null && data.isArray() && data.size() == 1 ? data.get(0) : null;
                log.warn("[COMPANY THREADS QUOTA] accountId={} reason=QUOTA_FULL_OR_INVALID dataCount={} usage={} total={} duration={}",
                        accountId, data != null && data.isArray() ? data.size() : -1,
                        quotaDiagnosticNumber(entry == null ? null : entry.path("quota_usage")),
                        quotaDiagnosticNumber(entry == null ? null : entry.path("config").path("quota_total")),
                        quotaDiagnosticNumber(entry == null ? null : entry.path("config").path("quota_duration")));
            }
            return available;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[COMPANY THREADS QUOTA] accountId={} reason=CHECK_EXCEPTION type={}",
                    accountId, e.getClass().getSimpleName());
            return false; // No token, response body, or credentials logged.
        }
    }

    public boolean companyLongTextPermission(UUID workspace, UUID accountId) {
        access.admin(workspace);
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM social_accounts WHERE id=? AND workspace_id=? AND platform='THREADS'
                    AND status='CONNECTED' AND token_expires_at>now()
                    AND nullif(btrim(access_token_encrypted),'') IS NOT NULL
                    AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=social_accounts.id
                        AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')))
                """, Boolean.class, accountId, workspace)) && companyReplyPermission(accountId);
    }

    private boolean companyReplyPermission(UUID accountId) {
        try {
            SocialAccount account = accounts.findById(accountId).orElseThrow();
            var app = apps.forAccount(account).orElse(null);
            if (app == null) return false;
            String token = decrypt(account.accessTokenEncrypted);
            var grant = ThreadsReplyGrant.verify(routes.forAccount(accountId), json, app.id(), app.secret(),
                    account.externalAccountId, token, false);
            if (!grant.verified()) {
                log.warn("[THREADS] Reply permission verification accountId={} outcome={} http={} code={} subcode={}",
                        accountId, grant.outcome(), grant.http(), grant.code(), grant.subcode());
            }
            return grant.verified();
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[THREADS] Reply permission verification failed accountId={} type={}", accountId, e.getClass().getSimpleName());
            return false;
        }
    }

    private static String providerErrorNumber(JsonNode value) {
        return value == null ? null : ThreadsAccountHealth.numeric(value.asText());
    }

    private static String quotaDiagnosticNumber(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToLong()
                ? Long.toString(value.longValue()) : "MISSING_OR_INVALID";
    }

    // Read-only proof for a reauthorized account, independent of publishing/brand assignment.
    // This never creates a container, changes a job, or bypasses quota.
    enum HealthAccess {VERIFIED, UNVERIFIED, RATE_LIMITED, AUTH_REJECTED}


    // Canonical comparison only; never request the supplied URL.
    static String recoveryLinkKey(String value) {
        if (value == null || value.length() > 2000) return null;
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                    || uri.getUserInfo() != null || uri.getPort() != -1
                    || !(host.equalsIgnoreCase("threads.net")
                    || host.equalsIgnoreCase("www.threads.net")
                    || host.equalsIgnoreCase("threads.com")
                    || host.equalsIgnoreCase("www.threads.com"))) return null;
            var match = java.util.regex.Pattern.compile(
                    "^/@([A-Za-z0-9._]{1,30})/post/([A-Za-z0-9_-]{1,64})/?$")
                    .matcher(uri.getRawPath());
            return match.matches()
                    ? match.group(1).toLowerCase(java.util.Locale.ROOT) + "/" + match.group(2)
                    : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    static boolean recoveryTimestampValid(String timestamp, OffsetDateTime incidentAt,
                                          OffsetDateTime now) {
        try {
            // Meta may return a basic offset (+0000) rather than +00:00.
            var published = OffsetDateTime.parse(timestamp.replaceFirst(
                    "([+-][0-9]{2})([0-9]{2})$", "$1:$2"));
            return published.isAfter(incidentAt) && !published.isAfter(now);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    String resolveRecoveryPostLink(UUID accountId, String externalId, String encryptedToken,
                                   String evidence, OffsetDateTime incidentAt) {
        String key = recoveryLinkKey(evidence);
        if (key == null || accountId == null || externalId == null
                || !externalId.matches("[0-9]+") || encryptedToken == null
                || incidentAt == null) return null;
        try {
            String token = decrypt(encryptedToken);
            String cursor = "";
            var seen = new java.util.HashSet<String>();
            // Bound work; only use the authorized account's own-posts endpoint.
            long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            for (int page = 0; page < 3; page++) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                String url = GRAPH_BASE + externalId
                        + "/threads?fields=id,permalink,timestamp&limit=50"
                        + (cursor.isEmpty() ? "" : "&after=" + enc(cursor));
                var request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofNanos(remaining))
                        .header("Authorization", "Bearer " + token).GET().build();
                var response = routes.forAccount(accountId)
                        .send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    log.warn("[THREADS RECOVERY] Own posts rejected accountId={} http={}",
                            accountId, response.statusCode());
                    return null;
                }
                JsonNode doc = json.readTree(response.body());
                if (doc == null || doc.hasNonNull("error") || !doc.path("data").isArray()) {
                    log.warn("[THREADS RECOVERY] Invalid own posts response accountId={}", accountId);
                    return null;
                }
                String found = null;
                for (JsonNode item : doc.path("data")) {
                    if (!key.equals(recoveryLinkKey(item.path("permalink").asText("")))) continue;
                    String id = item.path("id").asText("");
                    if (!id.matches("[0-9]{1,32}") || !recoveryTimestampValid(
                            item.path("timestamp").asText(""), incidentAt, OffsetDateTime.now())
                            || (found != null && !found.equals(id))) {
                        log.warn("[THREADS RECOVERY] Invalid matching post accountId={}", accountId);
                        return null;
                    }
                    found = id;
                }
                if (found != null) return found;
                if (doc.path("paging").path("next").asText("").isBlank()) break;
                String next = doc.path("paging").path("cursors").path("after").asText("");
                if (next.isBlank() || next.length() > 2048 || !seen.add(next)) break;
                cursor = next;
            }
            log.warn("[THREADS RECOVERY] Link not found within bounded own posts scan accountId={}", accountId);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn("[THREADS RECOVERY] Own posts verification failed accountId={} type={}",
                    accountId, ex.getClass().getSimpleName());
        }
        return null;
    }

    boolean verifyRecoveryPost(
            UUID accountId,
            String externalId,
            String encryptedToken,
            String postId,
            OffsetDateTime incidentAt) {

        if (accountId == null
                || externalId == null
                || !externalId.matches("[0-9]+")
                || encryptedToken == null
                || postId == null
                || !postId.matches("[0-9]+")
                || incidentAt == null) {
            return false;
        }

        try {
            var request = HttpRequest.newBuilder(
                            URI.create(GRAPH_BASE + postId
                                    + "?fields=id,owner,timestamp,permalink"))
                    .timeout(Duration.ofSeconds(20))
                    .header(
                            "Authorization",
                            "Bearer " + decrypt(encryptedToken))
                    .GET()
                    .build();

            var response = routes.forAccount(accountId)
                    .send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                return false;
            }

            JsonNode body = json.readTree(response.body());

            if (body == null
                    || body.hasNonNull("error")
                    || !postId.equals(body.path("id").asText(""))
                    || !externalId.equals(
                    body.path("owner").path("id").asText(""))) {
                return false;
            }

            if (!recoveryTimestampValid(body.path("timestamp").asText(""),
                    incidentAt, OffsetDateTime.now())) {
                log.warn("[THREADS RECOVERY] Post timestamp rejected accountId={}", accountId);
                return false;
            }

            URI permalink = URI.create(
                    body.path("permalink").asText(""));

            String host = permalink.getHost();

            return "https".equalsIgnoreCase(permalink.getScheme())
                    && permalink.getUserInfo() == null
                    && permalink.getPort() == -1
                    && host != null
                    && ("threads.net".equalsIgnoreCase(host)
                    || "www.threads.net".equalsIgnoreCase(host)
                    || "threads.com".equalsIgnoreCase(host)
                    || "www.threads.com".equalsIgnoreCase(host));

        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ex) {
            log.warn(
                    "[THREADS RECOVERY] Verification failed accountId={} type={}",
                    accountId,
                    ex.getClass().getSimpleName());

            return false;
        }
    }

    record HealthCheck(HealthAccess outcome, int http, String code, String subcode) {
        static HealthCheck unavailable() {
            return new HealthCheck(HealthAccess.UNVERIFIED, -1, null, null);
        }
    }

    HealthCheck verifyReauthorizedHealth(UUID accountId, String externalId, String encryptedToken) {
        if (externalId == null || !externalId.matches("[0-9]+")) return HealthCheck.unavailable();
        try {
            var request = HttpRequest.newBuilder(URI.create(GRAPH_BASE + externalId
                            + "/threads_publishing_limit?fields=quota_usage,config"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + decrypt(encryptedToken)).GET().build();
            var response = routes.forAccount(accountId).send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = null;
            try {
                body = json.readTree(response.body());
            } catch (Exception ignored) { /* 401/403 still definitive without JSON. */ }
            JsonNode error = body == null ? null : body.path("error");
            return new HealthCheck(healthAccess(response.statusCode(), body), response.statusCode(),
                    providerErrorNumber(error == null ? null : error.path("code")),
                    providerErrorNumber(error == null ? null : error.path("error_subcode")));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HealthCheck.unavailable();
        } catch (Exception e) {
            return HealthCheck.unavailable();
        }
    }

    static HealthAccess healthAccess(int status, JsonNode body) {
        int code = body == null ? -1 : body.path("error").path("code").asInt(-1);
        if (ThreadsAccountHealth.classify(status, Integer.toString(code),
                providerErrorNumber(body == null ? null : body.path("error").path("error_subcode"))) != null)
            return HealthAccess.AUTH_REJECTED;
        if (status == 429 || code == 4 || code == 17 || code == 32 || code == 613)
            return HealthAccess.RATE_LIMITED;
        if (status != 200 || body == null || body.hasNonNull("error"))
            return HealthAccess.UNVERIFIED;
        return companyQuotaResponseValid(body) ? HealthAccess.VERIFIED : HealthAccess.UNVERIFIED;
    }

    static boolean companyQuotaHasRoom(JsonNode response) {
        if (!companyQuotaResponseValid(response)) return false;
        var data = response.path("data").get(0);
        return data.path("quota_usage").longValue() < data.path("config").path("quota_total").longValue();
    }

    static boolean companyQuotaResponseValid(JsonNode response) {
        if (response == null || !response.path("data").isArray() || response.path("data").size() != 1) return false;
        var data = response.path("data").get(0);
        var usage = data.path("quota_usage");
        var total = data.path("config").path("quota_total");
        var duration = data.path("config").path("quota_duration");
        return usage.isIntegralNumber() && total.isIntegralNumber() && duration.isIntegralNumber()
                && usage.canConvertToLong() && total.canConvertToLong() && duration.canConvertToLong()
                && usage.longValue() >= 0 && total.longValue() > 0 && duration.longValue() > 0;
    }

    private ThreadsPublishingController.Result publishInternal(UUID jobId, boolean requireAdmin, SheetSnapshot dependency, UUID sheetRunId) {
        return publishInternal(jobId, requireAdmin, dependency, sheetRunId, null);
    }

    private ThreadsPublishingController.Result publishInternal(UUID jobId, boolean requireAdmin, SheetSnapshot dependency, UUID sheetRunId, CompanySheetDispatchGuard company) {
        var info = db.query("""
                SELECT p.workspace_id, a.platform, a.status AS account_status
                FROM publishing_jobs j
                JOIN posts p ON p.id = j.post_id
                JOIN social_accounts a ON a.id = j.social_account_id
                WHERE j.id = ?
                """, (rs, i) -> Map.of("workspaceId", rs.getObject("workspace_id", UUID.class), "platform", rs.getString("platform"), "accountStatus", rs.getString("account_status")), jobId);
        if (info.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Publishing job not found");
        if (requireAdmin) access.admin((UUID) info.getFirst().get("workspaceId"));
        if (!"THREADS".equals(info.getFirst().get("platform")))
            throw new ApiException(HttpStatus.BAD_REQUEST, "Job is not a Threads job");
        if (!"CONNECTED".equals(info.getFirst().get("accountStatus")))
            throw new ApiException(HttpStatus.CONFLICT, "Threads account is not connected");

        if (company != null) {
            UUID workspace = (UUID) info.getFirst().get("workspaceId");
            UUID accountId = db.queryForObject("SELECT social_account_id FROM publishing_jobs WHERE id=?", UUID.class, jobId);
            if (!companyQuotaAvailable(workspace, accountId))
                throw new ApiException(HttpStatus.CONFLICT, "META_QUOTA_UNAVAILABLE");
            String original = db.queryForObject("SELECT p.content FROM posts p JOIN publishing_jobs j ON j.post_id=p.id WHERE j.id=?", String.class, jobId);
            // Verify the account's reply grant BEFORE submitting even the root post.
            if (CompanyThreadsLongText.requiresParts(original) && !companyReplyPermission(accountId))
                throw new ApiException(HttpStatus.CONFLICT, "THREADS_REPLY_PERMISSION_REQUIRED");
        }
        Claim claim = tx.execute(status -> {
            if (company != null) company.lockForClaim(jobId);
            routes.lockJobAccount(jobId);
            // The gate is checked before any attempt is recorded. A closure after
            // admission does not interrupt or replay an in-flight publication.
            var appGate = availability.claimGate();
            if (!appGate.sql().isEmpty() && !Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
                        WHERE j.id=?
                    """ + appGate.sql() + ")", Boolean.class, append(new Object[]{jobId}, appGate.args()))))
                throw new ApiException(HttpStatus.CONFLICT, ThreadsAppAvailability.HOLD);
            String sql = """
                    UPDATE publishing_jobs j
                    SET status='PROCESSING', attempt_count=attempt_count+1,
                        processing_started_at=NOW(), locked_until=NOW()+INTERVAL '5 minutes',
                        next_retry_at=NULL
                    FROM posts p, social_accounts a
                    WHERE j.id=? AND j.post_id=p.id AND j.social_account_id=a.id
                      AND a.platform='THREADS' AND a.status='CONNECTED'
                      AND a.token_expires_at>now() AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
                      AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                          AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                      AND a.workspace_id=p.workspace_id
                      AND p.status IN ('READY','SCHEDULED')
                      AND p.approval_status='APPROVED'
                      AND (
                          (/* COMPANY_SAFE_RETRY */ FALSE)
                          OR (j.attempt_count=0
                              AND j.external_post_id IS NULL
                              AND j.published_at IS NULL
                              AND j.published_url IS NULL)
                          OR (
                              j.attempt_count BETWEEN 1 AND 2
                              AND j.external_post_id IS NULL
                              AND j.published_at IS NULL
                              AND j.published_url IS NULL
                              AND EXISTS (
                                  SELECT 1 FROM publishing_reviews r
                                  WHERE r.publishing_job_id=j.id
                                    AND r.attempt_number=j.attempt_count
                                    AND r.decision='CONFIRM_NOT_PUBLISHED'
                                    AND NULLIF(BTRIM(r.evidence),'') IS NOT NULL
                                    AND NULLIF(BTRIM(r.note),'') IS NOT NULL
                              )
                          )
                      )
                      AND j.status='PENDING'
                      AND COALESCE(j.scheduled_at,j.created_at)<=NOW()
                      AND NOT EXISTS (SELECT 1 FROM post_media m WHERE m.post_id=p.id
                          AND (m.public_url IS NULL OR btrim(m.public_url)=''
                               OR m.media_type IS NULL OR m.media_type NOT IN ('IMAGE','VIDEO','REEL')
                               OR (m.media_type='IMAGE' AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$')
                               OR (m.media_type IN ('VIDEO','REEL') AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$')))
                      AND (SELECT COUNT(*) FROM post_media m WHERE m.post_id=p.id) <= 20
                      AND (NOT EXISTS (SELECT 1 FROM post_media rm WHERE rm.post_id=p.id AND rm.media_type='REEL')
                           OR (SELECT COUNT(*) FROM post_media rm WHERE rm.post_id=p.id)=1)
                      AND (FALSE /* sheet carousel mode */ OR FALSE /* company mixed carousel */ OR
                          NOT EXISTS (SELECT 1 FROM post_media vm WHERE vm.post_id=p.id AND vm.media_type IN ('VIDEO','REEL'))
                          OR (SELECT COUNT(*) FROM post_media vm WHERE vm.post_id=p.id) = 1
                      )
                      AND (NOT EXISTS (SELECT 1 FROM campaign_jobs cj WHERE cj.publishing_job_id=j.id)
                           OR EXISTS (SELECT 1 FROM campaign_jobs cj JOIN campaigns c ON c.id=cj.campaign_id
                                      WHERE cj.publishing_job_id=j.id AND c.status='RUNNING'))
                    RETURNING j.id, j.attempt_count, j.social_account_id, p.content, p.topic
                    """;
            sql = sql.replace("AND a.token_expires_at>now()", appGate.sql() + " AND a.token_expires_at>now()");
            Object[] args = append(new Object[]{jobId}, appGate.args());
            if (dependency != null) {
                if (sheetRunId == null) {
                    sql = sql.replace("AND COALESCE(j.scheduled_at,j.created_at)<=NOW()",
                            "AND j.attempt_count=0 " + SHEET_SNAPSHOT_SQL);
                    sql = sql.replace("FALSE /* sheet carousel mode */", "TRUE /* sheet carousel mode */");
                    args = append(args, dependencyArgs(dependency));
                } else {
                    // Serialize Pause against the claim. Once claimed, an in-flight request may finish.
                    var active = db.query("SELECT id FROM threads_sheet_auto_runs WHERE id=? AND state='RUNNING' FOR UPDATE",
                            (rs, n) -> rs.getObject(1, UUID.class), sheetRunId);
                    if (active.isEmpty()) return null;
                    sql = sql.replace("AND COALESCE(j.scheduled_at,j.created_at)<=NOW()",
                            "AND j.scheduled_at<=NOW() " + SHEET_SNAPSHOT_SQL +
                                    " AND EXISTS (SELECT 1 FROM threads_sheet_auto_jobs sj JOIN threads_sheet_auto_runs sr ON sr.id=sj.run_id WHERE sj.job_id=j.id AND sr.id=? AND sr.state='RUNNING' AND sr.workspace_id=p.workspace_id AND sr.account_id=a.id AND sr.connection_id=CAST(? AS uuid) AND sj.scheduled_at=j.scheduled_at)");
                    args = append(append(args, dependencyArgs(dependency)), new Object[]{sheetRunId, dependency.connectionId()});
                }
            }
            if (sheetRunId == null) {
                sql = sql.replace("AND j.status='PENDING'", "AND j.status='PENDING' AND NOT EXISTS (SELECT 1 FROM threads_sheet_auto_jobs sj WHERE sj.job_id=j.id)");
            }
            if (company != null) {
                if(company.selfHostedConfigured()){
                    // Only allow a managed receipt in this existing company-scoped claim.
                    // The binding, exact URL, workspace, HMAC and file are rechecked in checkLocalClaim.
                    String owned="""
                         EXISTS (SELECT 1 FROM drive_import_media_bindings b
                           JOIN drive_persistent_media_mapping d ON d.workspace_id=b.workspace_id AND d.asset_key=b.asset_key
                           WHERE b.post_media_id=m.id AND b.workspace_id=p.workspace_id
                             AND b.source_url=m.source_url AND b.media_type=m.media_type
                             AND d.public_url=m.public_url
                             AND m.public_url ~ '^https://[a-z0-9.-]+/socialhub-media-v1/ref/')
                        """;
                    sql=sql.replace("OR (m.media_type='IMAGE' AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$')",
                           "OR (m.media_type='IMAGE' AND NOT ("+owned+") AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/image/upload/[^?#]+([?][^#]*)?$')")
                          .replace("OR (m.media_type IN ('VIDEO','REEL') AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$')",
                           "OR (m.media_type IN ('VIDEO','REEL') AND NOT ("+owned+") AND m.public_url !~* '^https://res[.]cloudinary[.]com/[^/?#]+/video/upload/[^?#]+([?][^#]*)?$')");
                }
                sql = sql.replace("FALSE /* company mixed carousel */", """
                        ((SELECT array_agg(cm.media_type::text ORDER BY cm.display_order,cm.id)
                            FROM post_media cm WHERE cm.post_id=p.id)=ARRAY['VIDEO','IMAGE']::text[]
                         OR (
                            (SELECT COUNT(*) FROM post_media cm WHERE cm.post_id=p.id) BETWEEN 3 AND 11
                            AND (SELECT COUNT(*) FROM post_media cm WHERE cm.post_id=p.id AND cm.media_type='VIDEO')=1
                            AND (SELECT COUNT(*) FROM post_media cm WHERE cm.post_id=p.id AND cm.media_type='IMAGE')=
                                (SELECT COUNT(*)-1 FROM post_media cm WHERE cm.post_id=p.id)
                            AND (SELECT cm.media_type FROM post_media cm WHERE cm.post_id=p.id
                                 ORDER BY cm.display_order DESC,cm.id DESC LIMIT 1)='VIDEO'
                         ))
                        """);
                // Only this scoped claim accepts the durable machine proof. Legacy/manual entry points do not.
                sql = sql.replace("/* COMPANY_SAFE_RETRY */ FALSE", "(" + CompanyThreadsRetryPolicy.CLAIM + ") OR (" + CompanyThreadsLongText.CLAIM + ")");
            }
            if (company == null) {
                // Company posts must never escape their own dispatcher via a legacy/manual entry point.
                sql = sql.replace("AND j.status='PENDING'", "AND j.status='PENDING' AND NOT EXISTS (SELECT 1 FROM company_sheet_draft_rows cd WHERE cd.post_id=p.id)");
            } else {
                sql = sql.replace("AND j.status='PENDING'", "AND j.status='PENDING' AND (j.next_retry_at IS NULL OR j.next_retry_at<=now()) AND EXISTS (SELECT 1 FROM company_sheet_dispatch_jobs cd WHERE cd.job_id=j.id)");
            }
            var rows = db.query(sql, (rs, i) -> new Claim(rs.getObject(1, UUID.class), rs.getInt(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), null, appGate), args);
            if (rows.isEmpty()) return null;
            Claim c = rows.getFirst();
            var admission = PublishingClaimGuard.check(db, c.jobId());
            if (admission != PublishingClaimGuard.Decision.ALLOWED) {
                // Runtime exception rolls back the existing claim transaction, including attempt_count.
                throw new ApiException(HttpStatus.CONFLICT, "Threads admission blocked: " + admission.name());
            }
            if (company != null) company.checkLocalClaim(c.jobId());
            db.update("INSERT INTO publishing_attempts (publishing_job_id,attempt_number,status) VALUES (?,?,'PROCESSING')", c.jobId(), c.attempt());
            var part = company == null ? null : CompanyThreadsLongText.claim(db, c.jobId(), c.attempt(), c.text());
            return new Claim(c.jobId(), c.attempt(), c.accountId(), c.text(), c.topic(), part, c.appGate());
        });
        if (claim == null)
            throw new ApiException(HttpStatus.CONFLICT, dependency == null ? "Job must be PENDING, eligible, due now, approved, and contain images or one video" : "Job or approved sheet snapshot is no longer eligible");

        boolean requestStarted = false;
        boolean publishStarted = false;
        SocialAccount attemptedAccount = null;
        CompanyThreadsPublishRecovery.Proof recoveryProof = null;
        var guardRecheck = new CompanyThreadsRetryPolicy.GuardRecheck();
        try {
            if (claim.text() == null || (claim.text().isBlank() && company == null)
                    || (claim.part() == null && claim.text().codePointCount(0, claim.text().length()) > 500))
                throw new IllegalArgumentException("Threads text must contain 1-500 characters unless a Company Sheet media post");
            SocialAccount account = accounts.findById(claim.accountId()).orElseThrow();
            attemptedAccount = account;
            // Credentials may have changed after the locked claim. Never send an unverified grant.
            if (!claim.appGate().matches(account)) throw new IllegalStateException(ThreadsAppAvailability.HOLD);
            HttpClient http = routes.forAccount(claim.accountId());
            if (account.tokenExpiresAt == null || !account.tokenExpiresAt.isAfter(OffsetDateTime.now()))
                throw new IllegalStateException("Threads token expired; reconnect account");
            String token = decrypt(account.accessTokenEncrypted);
            String userId = account.externalAccountId;
            if (!userId.matches("[0-9]+")) throw new IllegalArgumentException("Invalid Threads user ID");
            String base = GRAPH_BASE + userId;

            requireApprovedForPublish(claim.jobId(), claim.attempt());
            requireSheetSnapshot(claim.jobId(), claim.attempt(), dependency);
            List<MediaItem> media = getPostMedia(claim.jobId());
            boolean mixedCompany = company != null &&
                    DriveThreadsImportRules.isCompanyMixedOrder(media.stream().map(MediaItem::sourceType).toList());
            if(company==null)validateMedia(media, dependency != null);
            else company.validateJobMedia(claim.jobId(),media,dependency != null || mixedCompany);
            if (claim.text().isBlank() && media.isEmpty())
                throw new IllegalArgumentException("Empty Threads post requires media");
            if (dependency != null && !mediaSnapshot(media).equals(dependency.mediaHash()))
                throw new IllegalStateException("Approved media snapshot changed; no Threads request");
            requireSheetSnapshot(claim.jobId(), claim.attempt(), dependency);
            String subject = company == null ? null : verifyCompanyGuard(company, claim, media, userId, guardRecheck);
            if (!availability.stillAllowed(claim.accountId(),claim.appGate())) throw new IllegalStateException(ThreadsAppAvailability.HOLD);
            Map<UUID,String> mediaTickets=company==null?Map.of():company.mediaTickets(claim.jobId(),media);
            requestStarted = true;
            log.info("[THREADS] Creating container | jobId={}", claim.jobId());
            var part = claim.part();
            String creationId;
            if (part != null && part.no() > 1) {
                // Same account, reply to the last confirmed post; no image resend.
                creationId = requireContainerId(post(http, base + "/threads", "media_type=TEXT&text=" + enc(part.body()) + "&reply_to_id=" + enc(part.previousId()),
                        token, claim.jobId(), claim.attempt()));
            } else {
                String topicSuffix = company == null ? "" : ThreadsTopicTag.formSuffix(claim.topic(), subject);
                if (company != null && ThreadsTopicTag.hasCandidate(claim.topic(), subject) && topicSuffix.isEmpty())
                    log.warn("[THREADS] Invalid Company Sheet topic omitted | jobId={}", claim.jobId());
                if (!topicSuffix.isEmpty())
                    log.info("[THREADS] Company Sheet topic included | jobId={}, sourceColumn={}",
                            claim.jobId(), claim.topic() != null && !claim.topic().isBlank() ? "F" : "B");
                creationId = createThreadsContainer(http, base, token, part == null ? claim.text() : part.body(), claim.jobId(), claim.attempt(), media, sheetRunId != null, topicSuffix, company != null,mediaTickets);
            }
            log.info("[THREADS] Container created | jobId={}, creationId={}", claim.jobId(), creationId);
            // Video encoding can take longer than image processing.
            boolean videoPost = (part == null || part.no() == 1) && media.stream().anyMatch(m -> "VIDEO".equals(m.mediaType()));
            awaitContainerReady(http, creationId, token, claim.jobId(), videoPost ? 60 : 6);
            // Parent FINISHED can precede visibility at Meta's publish endpoint.
            // One publish attempt only: NEVER blindly retry /threads_publish.
            settleContainerForPublish(http, creationId, token, claim.jobId());
            requireSheetSnapshot(claim.jobId(), claim.attempt(), dependency);
            if (company != null) {
                if (!companyQuotaAvailable((UUID) info.getFirst().get("workspaceId"), claim.accountId()))
                    throw new IllegalStateException("Company Meta quota unavailable before publish");
                String verifiedSubject = verifyCompanyGuard(company, claim, media, userId, guardRecheck);
                if (!java.util.Objects.equals(subject, verifiedSubject))
                    throw new IllegalStateException("Approved Company Sheet subject changed; no publish");
            }
            log.info("[THREADS] Publishing container | jobId={}, creationId={}", claim.jobId(), creationId);
            // Save exact in-flight identity only for a non-multipart Company publication.
            // The proof is persisted with the UNKNOWN attempt if the publish API returns HTTP 5xx.
            if (company != null && part == null) {
                recoveryProof = CompanyThreadsPublishRecovery.proof(creationId, userId,
                        OffsetDateTime.now(), claim.text(), mediaSnapshot(media));
            }
            if (!availability.stillAllowed(claim.accountId(),claim.appGate())) throw new IllegalStateException(ThreadsAppAvailability.HOLD);
            if (company != null) requireApprovedForPublish(claim.jobId(), claim.attempt());
            publishStarted = true; // Any error after this point remains uncertain.
            JsonNode published = post(http, base + "/threads_publish", "creation_id=" + enc(creationId), token, claim.jobId(), claim.attempt());
            String postId = published.path("id").asText("");
            if (!postId.matches("[0-9]+")) throw new IllegalStateException("Threads published post ID missing");

            // IMPORTANT: persist successful publication BEFORE making any optional metadata request.
            // A failed permalink GET must NEVER turn an already published post into NEEDS_REVIEW.
            // Record each physical post, then wait for the brand cooldown before the next.
            // Only the final confirmed part produces a logical PUBLISHED receipt.
            if (part != null && !part.last()) {
                tx.executeWithoutResult(s -> {
                    CompanyThreadsLongText.confirm(db, claim.jobId(), claim.attempt(), part, postId);
                    if (db.update("""
                            UPDATE publishing_jobs SET status='PENDING',last_error=NULL,locked_until=NULL,
                              processing_started_at=NULL,next_retry_at=now()+interval '10 minutes'
                            WHERE id=? AND status='PROCESSING' AND attempt_count=?
                            """, claim.jobId(), claim.attempt()) != 1)
                        throw new IllegalStateException("Multipart continuation conflict");
                    if (db.update("""
                            UPDATE publishing_attempts SET status='SUCCESS',finished_at=now(),error_message=NULL
                            WHERE publishing_job_id=? AND attempt_number=? AND status='PROCESSING'
                            """, claim.jobId(), claim.attempt()) != 1)
                        throw new IllegalStateException("Multipart attempt conflict");
                });
                log.info("[THREADS] Company long text confirmed part {}/{} jobId={}", part.no(), part.total(), claim.jobId());
                return new ThreadsPublishingController.Result(jobId, "PENDING", null, null, "Long text part " + part.no() + "/" + part.total() + " confirmed; awaiting next part");
            }
            final String rootPostId = part == null || part.no() == 1 ? postId : part.rootId();
            tx.executeWithoutResult(s -> {
                if (part != null) CompanyThreadsLongText.confirm(db, claim.jobId(), claim.attempt(), part, postId);
                int n = db.update("""
                        UPDATE publishing_jobs SET status='PUBLISHED', external_post_id=?, published_url=NULL,
                            published_at=COALESCE((SELECT lp.published_at FROM company_sheet_threads_parts lp WHERE lp.job_id=? AND lp.part_no=1 AND lp.state='PUBLISHED'),NOW()),
                            last_error=NULL, locked_until=NULL, next_retry_at=NULL
                        WHERE id=? AND status='PROCESSING' AND attempt_count=?
                        """, rootPostId, claim.jobId(), claim.jobId(), claim.attempt());
                if (n != 1) throw new IllegalStateException("Job update conflict after publishing");
                db.update("""
                        UPDATE publishing_attempts SET status='SUCCESS',finished_at=NOW(),error_message=NULL
                        WHERE publishing_job_id=? AND attempt_number=?
                        """, claim.jobId(), claim.attempt());
                // Link to Excel rows, if the post originated from an Excel import.
                db.update("""
                        UPDATE excel_import_rows e
                        SET processing_status='PUBLISHED'
                        FROM publishing_jobs j
                        WHERE j.id=? AND e.post_id=j.post_id
                          AND EXISTS (SELECT 1 FROM excel_imports i WHERE i.id=e.import_id AND i.social_account_id=j.social_account_id)
                        """, claim.jobId());
            });
            log.info("[THREADS] Published | jobId={}, postId={}", claim.jobId(), postId);

            // GET only. Never reissue threads_publish to recover a permalink.
            String finalUrl = null;
            try {
                String confirmedUrl = fetchPermalinkWithRetry(http, rootPostId, token, claim.jobId());
                saveConfirmedPermalink(claim.jobId(), rootPostId, confirmedUrl);
                finalUrl = confirmedUrl; // Report a URL only after the DB transaction commits.
                log.info("[THREADS] Permalink saved | jobId={}, postId={}, url={}", claim.jobId(), rootPostId, finalUrl);
            } catch (Exception linkEx) {
                if (linkEx instanceof InterruptedException) Thread.currentThread().interrupt();
                if (linkEx instanceof ThreadsApiException api)
                    ThreadsAccountHealth.rejected(db, claim.accountId(), account.lastConnectedAt, account.accessTokenEncrypted,
                            api.httpStatus, api.code, api.subcode);
                log.warn("[THREADS] Published but permalink could not be saved. " + "Do NOT republish; recover with GET /v1.0/{}?fields=id,permalink. " + "jobId={}, reason={}", rootPostId, claim.jobId(), linkEx.toString());
            }
            return new ThreadsPublishingController.Result(jobId, "PUBLISHED", rootPostId, finalUrl, finalUrl == null ? "Published to Threads; permalink pending reconciliation" : "Published to Threads");
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            if (attemptedAccount != null && ex instanceof ThreadsApiException api) {
                ThreadsAccountHealth.rejected(db, claim.accountId(), attemptedAccount.lastConnectedAt,
                        attemptedAccount.accessTokenEncrypted, api.httpStatus, api.code, api.subcode);
            }
            boolean safeFailure = isSafeSheetContainerFailure(sheetRunId != null, requestStarted, publishStarted, ex);
            boolean companySafe = company != null && !publishStarted && (
                    (ex instanceof ApiException api && CompanyThreadsRetryPolicy.isTransientGuard(api))
                            || (requestStarted && isTransientContainerFailure(ex)));
            if (claim.part() != null) {
                var part = claim.part();
                boolean retry = companySafe && part.tries() < 3;
                String message = retry ? CompanyThreadsLongText.SAFE_PROOF : "Long Threads text part " + part.no() + "/" + part.total() + " requires review; do not republish root.";
                String jobStatus = retry ? "PENDING" : "NEEDS_REVIEW";
                String attemptStatus = publishStarted ? "UNKNOWN" : "FAILED";
                log.warn("[THREADS] Long text part {}/{} jobId={} publishSubmitted={} retrySafe={}", part.no(), part.total(), jobId, publishStarted, retry);
                tx.executeWithoutResult(s -> {
                    CompanyThreadsLongText.failure(db, jobId, claim.attempt(), part, retry);
                    if (db.update("""
                            UPDATE publishing_jobs SET status=?,last_error=?,locked_until=NULL,
                              next_retry_at=CASE WHEN ? THEN now()+interval '5 minutes' ELSE NULL END
                            WHERE id=? AND status='PROCESSING' AND attempt_count=?
                            """, jobStatus, message, retry, jobId, claim.attempt()) != 1)
                        throw new IllegalStateException("Multipart job state conflict");
                    if (db.update("""
                            UPDATE publishing_attempts SET status=?,error_message=?,finished_at=now()
                            WHERE publishing_job_id=? AND attempt_number=? AND status='PROCESSING'
                            """, attemptStatus, message, jobId, claim.attempt()) != 1)
                        throw new IllegalStateException("Multipart attempt state conflict");
                });
                return new ThreadsPublishingController.Result(jobId, jobStatus, null, null, message);
            }
            // Multipart work above retains its dedicated review handling, since earlier
            // parts may be visible. Only classify this exact non-multipart attempt.
            boolean restrictedBeforePublish = restrictionBeforePublish(requestStarted, publishStarted, ex);
            boolean companyRetry = !restrictedBeforePublish
                    && CompanyThreadsRetryPolicy.canRetry(company != null, publishStarted, companySafe, claim.attempt());
            log.error("[THREADS] Publishing failed. jobId={}, attempt={}, requestStarted={}, publishStarted={}",
                    claim.jobId(), claim.attempt(), requestStarted, publishStarted, ex);
            String message = restrictedBeforePublish
                    ? CompanyThreadsRetryPolicy.RESTRICTION_ERROR
                    : companyRetry ? CompanyThreadsRetryPolicy.PROOF
                    : companySafe ? CompanyThreadsRetryPolicy.TERMINAL_ERROR
                    : safeFailure
                    ? SAFE_CONTAINER_FAILURE + "Container preparation timed out or returned HTTP 5xx; no publish request submitted. No automatic job retry."
                    : requestStarted ? "Threads result uncertain. Review Backend logs and Threads before any retry."
                    : "Threads validation failed before sending request";
            boolean uncertain = requestStarted && !safeFailure && !companySafe && !restrictedBeforePublish;
            String jobStatus = companyRetry ? "PENDING" : uncertain ? "NEEDS_REVIEW" : "FAILED";
            String attemptStatus = uncertain ? "UNKNOWN" : "FAILED";
            final String attemptMessage = uncertain && publishStarted && recoveryProof != null
                    && ex instanceof ThreadsApiException api && api.endpoint.endsWith("/threads_publish")
                    && api.httpStatus >= 500 && api.httpStatus <= 599
                    ? recoveryProof.encode() : message;
            tx.executeWithoutResult(s -> {
                int changed = db.update("""
                        UPDATE publishing_jobs SET status=?,last_error=?,locked_until=NULL,
                            next_retry_at=CASE WHEN ? THEN now()+interval '5 minutes' ELSE NULL END
                        WHERE id=? AND status='PROCESSING' AND attempt_count=?
                        """, jobStatus, message, companyRetry, claim.jobId(), claim.attempt());
                if (changed != 1)
                    throw new IllegalStateException("Job state changed during failure handling; review required");
                int attemptChanged = db.update("""
                        UPDATE publishing_attempts SET status=?,error_message=?,finished_at=NOW()
                        WHERE publishing_job_id=? AND attempt_number=? AND status='PROCESSING'
                        """, attemptStatus, attemptMessage, claim.jobId(), claim.attempt());
                if (attemptChanged != 1)
                    throw new IllegalStateException("Attempt state changed during failure handling; review required");
            });
            return new ThreadsPublishingController.Result(jobId, jobStatus, null, null, message);
        }
    }

    private String verifyCompanyGuard(CompanySheetDispatchGuard company, Claim claim, List<MediaItem> media,
                                      String userId, CompanyThreadsRetryPolicy.GuardRecheck recheck)
            throws InterruptedException {
        // A single extra read is permitted only with enough lease for that read
        // plus the existing 65-second publish safety window. Multipart retains
        // its own retry/part ledger and does not use this new recheck.
        if (claim.part() != null)
            return company.verifyClaimedJob(claim.jobId(), claim.text(), claim.topic(), mediaSnapshot(media), userId);
        String subject = recheck.verify(
                () -> company.verifyClaimedJob(claim.jobId(), claim.text(), claim.topic(), mediaSnapshot(media), userId),
                () -> Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM publishing_jobs
                          WHERE id=? AND status='PROCESSING' AND attempt_count=?
                            AND locked_until>now()+interval '100 seconds')
                        """, Boolean.class, claim.jobId(), claim.attempt())),
                () -> {
                    log.info("[THREADS] Rechecking transient Company Sheet guard | jobId={}, attempt={}",claim.jobId(),claim.attempt());
                    Thread.sleep(2000);
                });
        requireApprovedForPublish(claim.jobId(), claim.attempt());
        return subject;
    }

    private record UncertainCompany(UUID account, String externalAccount, String text,
                                    String media, String proof, int attempt) {}

    // Same source/account/attempt and immutable submitted snapshot. Older UNKNOWN
    // attempts without this machine proof remain on the manual review path.
    private UncertainCompany uncertainCompany(UUID workspace, UUID job, boolean lock) {
        var rows = db.query("""
                SELECT a.id,a.external_account_id,p.content,m.media_snapshot,pa.error_message,j.attempt_count
                FROM company_sheet_dispatch_jobs m
                JOIN company_sheet_sources s ON s.id=m.source_id
                JOIN company_sheet_dispatch_status l ON l.source_id=s.id
                JOIN company_sheet_discovery dis ON dis.source_id=s.id AND dis.actor_user_id=l.actor_user_id
                JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number
                JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
                JOIN posts p ON p.id=j.post_id AND p.workspace_id=s.workspace_id
                JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id
                JOIN publishing_attempts pa ON pa.publishing_job_id=j.id AND pa.attempt_number=j.attempt_count
                WHERE s.workspace_id=? AND j.id=? AND s.target_platform='THREADS'
                  AND s.desired_enabled AND l.live_enabled AND dis.auto_enabled AND l.actor_user_id=?
                  AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now()
                  AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                    AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                  AND j.status='NEEDS_REVIEW' AND j.external_post_id IS NULL
                  AND j.published_at IS NULL AND j.published_url IS NULL AND j.locked_until IS NULL
                  AND j.last_error='Threads result uncertain. Review Backend logs and Threads before any retry.'
                  AND pa.status='UNKNOWN' AND pa.finished_at IS NOT NULL AND pa.finished_at>=pa.started_at
                  AND pa.error_message LIKE 'COMPANY_THREADS_HTTP5XX_V1|%'
                  AND NOT EXISTS(SELECT 1 FROM publishing_attempts old WHERE old.publishing_job_id=j.id
                    AND old.attempt_number<>j.attempt_count AND old.status IN ('UNKNOWN','SUCCESS','PROCESSING'))
                  AND NOT EXISTS(SELECT 1 FROM publishing_reviews r WHERE r.publishing_job_id=j.id AND r.attempt_number=j.attempt_count)
                  AND NOT EXISTS(SELECT 1 FROM company_sheet_threads_parts t WHERE t.job_id=j.id)
                  AND NOT EXISTS(SELECT 1 FROM company_sheet_receipt_writeback w WHERE w.job_id=j.id
                    OR (w.source_id=s.id AND w.source_row_number=d.source_row_number))
                  AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.post_id=p.id AND other.id<>j.id)
                """ + (lock ? " FOR UPDATE OF j" : ""),
                (rs,n)->new UncertainCompany(rs.getObject(1,UUID.class),rs.getString(2),
                        rs.getString(3),rs.getString(4),rs.getString(5),rs.getInt(6)),
                workspace,job,access.userId());
        return rows.size()==1 ? rows.getFirst() : null;
    }

    /**
     * GET-only reconciliation of a known 5xx after submitting threads_publish.
     * A published container is necessary, but never by itself sufficient.
     * No negative result authorizes retry or marks a row complete.
     */
    public boolean recoverCompanyUncertain(UUID workspace, UUID jobId, CompanySheetDispatchGuard guard) {
        access.admin(workspace);
        if (guard == null || !guard.enabled()) return false;
        try {
            var row=uncertainCompany(workspace,jobId,false);
            if(row==null) return false;
            var proof=CompanyThreadsPublishRecovery.parse(row.proof());
            var media=getPostMedia(jobId);
            if(!row.media().equals(mediaSnapshot(media))
                    || !CompanyThreadsPublishRecovery.eligible(proof,OffsetDateTime.now(),row.externalAccount(),row.text(),row.media()))
                return false;
            var account=accounts.findById(row.account()).orElseThrow();
            if(!row.externalAccount().equals(account.externalAccountId)
                    || account.tokenExpiresAt==null || !account.tokenExpiresAt.isAfter(OffsetDateTime.now())) return false;
            var http=routes.forAccount(row.account());
            String token=decrypt(account.accessTokenEncrypted);
            var container=recoveryGet(http,proof.container()+"?fields=id,status",token);
            if(!proof.container().equals(container.path("id").asText(""))
                    || !"PUBLISHED".equals(container.path("status").asText(""))) return false;

            var own=recoveryGet(http,row.externalAccount()+"/threads?fields=id,text,permalink,timestamp,media_type&limit=50",token);
            var data=own.path("data");
            if(!data.isArray() || data.size()>50) return false;
            var listed=new java.util.ArrayList<CompanyThreadsPublishRecovery.Listed>();
            for(JsonNode item:data){
                listed.add(new CompanyThreadsPublishRecovery.Listed(item.path("id").asText(""),
                        item.path("text").asText(""),item.path("permalink").asText(""),
                        item.path("media_type").asText(""),
                        CompanyThreadsPublishRecovery.timestamp(item.path("timestamp").asText(""))));
            }
            var candidate=CompanyThreadsPublishRecovery.unique(proof,row.text(),listed,
                    !own.path("paging").path("next").asText("").isBlank(),OffsetDateTime.now());
            if(candidate==null) return false;
            var types=media.stream().map(MediaItem::mediaType).toList();
            if(!CompanyThreadsPublishRecovery.mediaType(types).equals(candidate.type())) return false;
            String id=candidate.id();
            String url=candidate.url();
            String key=recoveryLinkKey(url);
            if(key==null) return false;
            // Re-fetch the candidate itself; verify owner and exact receipt metadata.
            String fields="id,owner,text,permalink,timestamp,media_type"+(types.size()>1?",children":"");
            var detail=recoveryGet(http,id+"?fields="+fields,token);
            var at=CompanyThreadsPublishRecovery.timestamp(detail.path("timestamp").asText(""));
            var listedAt=candidate.timestamp();
            if(!id.equals(detail.path("id").asText(""))
                    || !row.externalAccount().equals(detail.path("owner").path("id").asText(""))
                    || !row.text().equals(detail.path("text").asText(""))
                    || !key.equals(recoveryLinkKey(detail.path("permalink").asText("")))
                    || !CompanyThreadsPublishRecovery.mediaType(types).equals(detail.path("media_type").asText(""))
                    || !CompanyThreadsPublishRecovery.within(proof,at,OffsetDateTime.now())
                    || listedAt==null || !at.isEqual(listedAt)) return false;
            if(types.size()>1){
                var children=detail.path("children").path("data");
                if(!children.isArray() || children.size()!=types.size()
                        || !detail.path("children").path("paging").path("next").asText("").isBlank()) return false;
                var ids=new java.util.HashSet<String>();
                for(JsonNode child:children){
                    String childId=child.path("id").asText("");
                    if(!CompanyThreadsPublishRecovery.numeric(childId) || !ids.add(childId)) return false;
                }
            }
            var match=new CompanyThreadsPublishRecovery.Match(id,detail.path("permalink").asText(""),at);
            Boolean recovered=tx.execute(status -> {
                if(!row.equals(uncertainCompany(workspace,jobId,true))
                        || !row.media().equals(mediaSnapshot(getPostMedia(jobId)))
                        || !CompanyThreadsPublishRecovery.eligible(proof,OffsetDateTime.now(),row.externalAccount(),row.text(),row.media()))
                    return false;
                // Never reuse a recorded receipt. Also fail closed if another local
                // attempt for the same account overlaps the possible publication window.
                if(Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM publishing_jobs other
                        WHERE other.id<>? AND (other.external_post_id=?
                          OR (other.social_account_id=? AND other.processing_started_at
                              BETWEEN CAST(? AS timestamptz)-interval '2 minutes'
                                  AND CAST(? AS timestamptz)+interval '2 minutes')))
                        """,Boolean.class,jobId,match.id(),row.account(),proof.submitted(),proof.submitted()))) return false;
                if(db.update("""
                        UPDATE publishing_jobs SET status='PUBLISHED',external_post_id=?,published_url=?,published_at=?,
                          last_error=NULL,locked_until=NULL,next_retry_at=NULL
                        WHERE id=? AND status='NEEDS_REVIEW' AND attempt_count=?
                        """,match.id(),match.url(),match.timestamp(),jobId,row.attempt())!=1)
                    throw new IllegalStateException("Company recovery job conflict");
                // Preserve UNKNOWN in the attempt audit: the original call returned 5xx.
                // The machine proof remains attached to it; this receipt records the verified outcome.
                db.update("""
                        UPDATE excel_import_rows e SET processing_status='PUBLISHED',published_at=?,published_url=?
                        FROM publishing_jobs j WHERE j.id=? AND e.post_id=j.post_id
                          AND EXISTS(SELECT 1 FROM excel_imports i WHERE i.id=e.import_id AND i.social_account_id=j.social_account_id)
                        """,match.timestamp(),match.url(),jobId);
                return true;
            });
            if(Boolean.TRUE.equals(recovered)){
                log.info("[THREADS] Company HTTP5XX receipt recovered jobId={} postId={} publishedAt={}",jobId,match.id(),match.timestamp());
                return true;
            }
        }catch(Exception ex){
            if(ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[THREADS] Company HTTP5XX verification deferred jobId={} type={}",jobId,ex.getClass().getSimpleName());
        }
        return false;
    }

    /** Verify a manually supplied Company Threads receipt using the authorized account.
     * Do not replace remote publication time with the administrator's review time. */
    public OffsetDateTime verifyCompanyReviewTimestamp(UUID workspace, UUID jobId, String id, String url) {
        access.admin(workspace);
        String key=recoveryLinkKey(url);
        if(!CompanyThreadsPublishRecovery.numeric(id) || key==null)
            throw new ApiException(HttpStatus.CONFLICT,"Valid Threads post ID and permalink required");
        record ReviewTarget(UUID account,String externalId,String text,OffsetDateTime started){}
        try{
            var rows=db.query("""
                    SELECT a.id,a.external_account_id,p.content,j.processing_started_at
                    FROM company_sheet_dispatch_jobs m JOIN company_sheet_sources s ON s.id=m.source_id
                    JOIN company_sheet_draft_rows d ON d.source_id=s.id AND d.source_row_number=m.source_row_number
                    JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
                    JOIN posts p ON p.id=j.post_id AND p.workspace_id=s.workspace_id
                    JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id
                    WHERE s.workspace_id=? AND s.target_platform='THREADS' AND j.id=? AND j.status='NEEDS_REVIEW'
                      AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now()
                      AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                        AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                      AND NOT EXISTS(SELECT 1 FROM publishing_jobs other WHERE other.id<>j.id AND other.external_post_id=?)
                    """,(rs,n)->new ReviewTarget(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getObject(4,OffsetDateTime.class)),
                    workspace,jobId,id);
            if(rows.size()==1){
                var row=rows.getFirst();
                var account=accounts.findById(row.account()).orElseThrow();
                if(CompanyThreadsPublishRecovery.numeric(row.externalId())
                        && row.externalId().equals(account.externalAccountId) && row.started()!=null
                        && account.tokenExpiresAt!=null && account.tokenExpiresAt.isAfter(OffsetDateTime.now())){
                    var post=recoveryGet(routes.forAccount(row.account()),id+"?fields=id,owner,text,permalink,timestamp",
                            decrypt(account.accessTokenEncrypted));
                    var at=CompanyThreadsPublishRecovery.timestamp(post.path("timestamp").asText(""));
                    if(id.equals(post.path("id").asText(""))
                            && row.externalId().equals(post.path("owner").path("id").asText(""))
                            && java.util.Objects.equals(row.text(),post.path("text").asText(""))
                            && key.equals(recoveryLinkKey(post.path("permalink").asText("")))
                            && at!=null && !at.isBefore(row.started().minusMinutes(1)) && !at.isAfter(OffsetDateTime.now()))
                        return at;
                }
            }
        }catch(Exception ex){
            if(ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[THREADS] Company review timestamp verification failed jobId={} type={}",jobId,ex.getClass().getSimpleName());
        }
        throw new ApiException(HttpStatus.CONFLICT,"Cannot verify actual Threads publication time; keep job in review");
    }

    private JsonNode recoveryGet(HttpClient http,String path,String token) throws Exception{
        var request=HttpRequest.newBuilder(URI.create(GRAPH_BASE+path))
                .timeout(Duration.ofSeconds(8)).header("Authorization","Bearer "+token).GET().build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200) throw new IllegalStateException("Provider recovery read rejected");
        var doc=json.readTree(response.body());
        if(doc==null || doc.hasNonNull("error")) throw new IllegalStateException("Invalid provider recovery response");
        return doc;
    }

    private void saveConfirmedPermalink(UUID jobId, String postId, String confirmedUrl) {
        tx.executeWithoutResult(status -> {
            int updated = db.update("""
                    UPDATE publishing_jobs SET published_url=?
                    WHERE id=? AND status='PUBLISHED' AND external_post_id=?
                      AND (nullif(btrim(published_url),'') IS NULL OR published_url=?)
                    """, confirmedUrl, jobId, postId, confirmedUrl);
            if (updated != 1) throw new IllegalStateException("Permalink update conflict");
            db.update("""
                    UPDATE excel_import_rows e SET processing_status='PUBLISHED', published_url=?
                    FROM publishing_jobs j
                    WHERE j.id=? AND j.status='PUBLISHED' AND j.external_post_id=? AND e.post_id=j.post_id
                      AND EXISTS (SELECT 1 FROM excel_imports i WHERE i.id=e.import_id AND i.social_account_id=j.social_account_id)
                    """, confirmedUrl, jobId, postId);
        });
    }

    /**
     * Company permalink recovery is GET-only; it must never send threads_publish again.
     */
    public boolean recoverCompanyPermalink(UUID workspace, UUID jobId, CompanySheetDispatchGuard guard) {
        access.admin(workspace);
        if (guard == null || !guard.enabled()) return false;
        record Receipt(UUID account, String externalId) {
        }
        try {
            var receipts = db.query("""
                    SELECT a.id,j.external_post_id FROM company_sheet_dispatch_jobs m
                    JOIN company_sheet_sources s ON s.id=m.source_id
                    JOIN company_sheet_dispatch_status l ON l.source_id=s.id
                    JOIN company_sheet_discovery dis ON dis.source_id=s.id AND dis.actor_user_id=l.actor_user_id
                    JOIN company_sheet_draft_rows d ON d.source_id=m.source_id AND d.source_row_number=m.source_row_number
                    JOIN publishing_jobs j ON j.id=m.job_id AND j.post_id=d.post_id
                    JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=s.workspace_id
                    WHERE s.workspace_id=? AND j.id=? AND l.live_enabled AND s.desired_enabled AND dis.auto_enabled AND l.actor_user_id=?
                      AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now()
                      AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                        AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                      AND j.status='PUBLISHED' AND j.published_at IS NOT NULL AND j.external_post_id ~ '^[0-9]+$'
                      AND nullif(btrim(j.published_url),'') IS NULL
                    """, (rs, n) -> new Receipt(rs.getObject(1, UUID.class), rs.getString(2)), workspace, jobId, access.userId());
            if (receipts.size() != 1) return false;
            var r = receipts.getFirst();
            var account = accounts.findById(r.account()).orElseThrow();
            if (account.tokenExpiresAt == null || !account.tokenExpiresAt.isAfter(OffsetDateTime.now())) return false;
            try {
                saveConfirmedPermalink(jobId, r.externalId(), fetchPermalinkWithRetry(routes.forAccount(r.account()), r.externalId(), decrypt(account.accessTokenEncrypted), jobId));
                return true;
            } catch (ThreadsApiException api) {
                ThreadsAccountHealth.rejected(db, r.account(), account.lastConnectedAt, account.accessTokenEncrypted, api.httpStatus, api.code, api.subcode);
                throw api;
            }
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[THREADS] Company permalink GET failed | jobId={}, cause={}", jobId, ex.getClass().getSimpleName());
            return false;
        }
    }

    // Scoped GET-only recovery: no container creation, job claim or publish call.
    boolean recoverSheetPermalink(UUID runId, UUID workspaceId, UUID accountId, UUID jobId) {
        access.admin(workspaceId);
        if (!sheetAutoEnabled) return false;
        try {
            var ids = db.query("""
                    SELECT j.external_post_id FROM threads_sheet_auto_jobs m
                    JOIN threads_sheet_auto_runs r ON r.id=m.run_id
                    JOIN publishing_jobs j ON j.id=m.job_id AND j.social_account_id=r.account_id
                    JOIN posts p ON p.id=j.post_id AND p.workspace_id=r.workspace_id
                    JOIN social_accounts a ON a.id=r.account_id AND a.workspace_id=r.workspace_id
                    WHERE r.id=? AND r.workspace_id=? AND r.account_id=? AND j.id=?
                      AND r.state IN ('QUEUED','PREPARING','RUNNING') AND a.platform='THREADS' AND a.status='CONNECTED'
                      AND a.token_expires_at>now()
                      AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                          AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                      AND j.status='PUBLISHED' AND j.published_at IS NOT NULL
                      AND j.external_post_id ~ '^[0-9]+$' AND nullif(btrim(j.published_url),'') IS NULL
                    """, (rs, n) -> rs.getString(1), runId, workspaceId, accountId, jobId);
            if (ids.size() != 1) return false;
            SocialAccount account = accounts.findById(accountId).orElseThrow();
            if (account.tokenExpiresAt == null || !account.tokenExpiresAt.isAfter(OffsetDateTime.now())) return false;
            String postId = ids.getFirst();
            String url;
            try {
                url = fetchPermalinkWithRetry(routes.forAccount(accountId), postId, decrypt(account.accessTokenEncrypted), jobId);
            } catch (ThreadsApiException api) {
                ThreadsAccountHealth.rejected(db, accountId, account.lastConnectedAt, account.accessTokenEncrypted,
                        api.httpStatus, api.code, api.subcode);
                throw api;
            }
            saveConfirmedPermalink(jobId, postId, url);
            return true;
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("[THREADS] GET-only permalink recovery failed | jobId={}, cause={}", jobId, ex.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Fetch the canonical permalink from Meta using the published media ID.
     */
    static boolean permalinkAuthRejected(Exception error) {
        return error instanceof ThreadsApiException api && ThreadsAccountHealth.classify(api.httpStatus, api.code, api.subcode) != null;
    }

    private String fetchPermalinkWithRetry(HttpClient http, String postId, String token, UUID jobId) throws Exception {
        Exception last = null;
        for (int check = 1; check <= 3; check++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(GRAPH_BASE + postId + "?fields=id,permalink")).timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token).GET().build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() / 100 != 2) {
                    JsonNode error = null;
                    try {
                        error = json.readTree(response.body()).path("error");
                    } catch (Exception ignored) { /* Never log a raw provider body or credential. */ }
                    throw new ThreadsApiException("permalink GET", response.statusCode(),
                            providerErrorNumber(error == null ? null : error.path("code")),
                            providerErrorNumber(error == null ? null : error.path("error_subcode")));
                }
                JsonNode body = json.readTree(response.body());
                if (!postId.equals(body.path("id").asText(""))) {
                    throw new IllegalStateException("Threads permalink GET returned a mismatched post ID");
                }
                String permalink = body.path("permalink").asText("").strip();
                URI uri = URI.create(permalink);
                String host = uri.getHost();
                if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || !("threads.net".equalsIgnoreCase(host) || "www.threads.net".equalsIgnoreCase(host) || "threads.com".equalsIgnoreCase(host) || "www.threads.com".equalsIgnoreCase(host)) || uri.getUserInfo() != null || uri.getPort() != -1) {
                    throw new IllegalStateException("Meta returned an invalid Threads permalink");
                }
                return permalink;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                last = e;
                log.warn("[THREADS] Permalink not available yet | jobId={}, check={}/3, reason={}", jobId, check, e.toString());
                // Auth/access errors are not propagation delays. No additional requests with this rejected token.
                if (permalinkAuthRejected(e)) throw e;
                if (check < 3) Thread.sleep(1500L);
            }
        }
        throw new IllegalStateException("Could not fetch Threads permalink after publication", last);
    }

    // REEL is a Facebook source classification. Threads publishes the same asset as VIDEO.
    // Normalize only the local DTO; never UPDATE post_media or mutate the shared Post.
    static String normalizeMediaType(String sourceType) {
        return "REEL".equals(sourceType) ? "VIDEO" : sourceType;
    }

    static boolean validThreadsMediaUrl(String normalizedType, String publicUrl) {
        String resource = "IMAGE".equals(normalizedType) ? "image" : "VIDEO".equals(normalizedType) ? "video" : null;
        if (resource == null || publicUrl == null || publicUrl.isBlank()) return false;
        try {
            URI uri = URI.create(publicUrl);
            return "https".equalsIgnoreCase(uri.getScheme()) && "res.cloudinary.com".equalsIgnoreCase(uri.getHost()) && uri.getUserInfo() == null && uri.getPort() == -1 && uri.getFragment() == null && uri.getRawPath() != null && uri.getRawPath().matches("(?i)/[^/]+/" + resource + "/upload/.+");
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private List<MediaItem> getPostMedia(UUID jobId) {
        return db.query("""
                SELECT m.id, m.public_url, m.media_type
                FROM post_media m
                JOIN publishing_jobs j ON j.post_id = m.post_id
                WHERE j.id = ?
                ORDER BY m.display_order ASC, m.id ASC
                """, (rs, i) -> new MediaItem(rs.getObject("id", UUID.class), rs.getString("public_url"), rs.getString("media_type")), jobId);
    }

    public static String mediaSnapshot(List<MediaItem> media) {
        return media.stream().map(m -> m.id() + ":" + m.sourceType() + ":" + m.publicUrl())
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    public static void validateMedia(List<MediaItem> media, boolean allowMixedCarousel) {
        validateMedia(media,allowMixedCarousel,item->false);
    }
    public static void validateMedia(List<MediaItem> media, boolean allowMixedCarousel, java.util.function.Predicate<MediaItem> authorizedManaged) {
        if (media.size() > 20)
            throw new IllegalArgumentException("Threads supports at most 20 media items per carousel");
        if (media.size() > 1 && media.stream().anyMatch(m -> "REEL".equals(m.sourceType())))
            throw new IllegalArgumentException("REEL requires exactly one video");
        if (!allowMixedCarousel && media.size() > 1 && media.stream().anyMatch(m -> "VIDEO".equals(m.mediaType())))
            throw new IllegalArgumentException("Legacy route accepts images or one video only");
        for (MediaItem item : media) {
            if (!validThreadsMediaUrl(item.mediaType(), item.publicUrl()) && !authorizedManaged.test(item))
                throw new IllegalArgumentException("Use a public Cloudinary HTTPS upload URL matching IMAGE or VIDEO");
        }
    }

    public static String mediaForm(MediaItem item, boolean child) {
        if (!validThreadsMediaUrl(item.mediaType(), item.publicUrl()))
            throw new IllegalArgumentException("Invalid Threads media");
        String form = "VIDEO".equals(item.mediaType())
                ? "media_type=VIDEO&video_url=" + enc(item.publicUrl())
                : "media_type=IMAGE&image_url=" + enc(item.publicUrl());
        return form + (child ? "&is_carousel_item=true" : "");
    }

    static String containerMediaForm(MediaItem item, boolean child, boolean companySheet) {
        // Derive delivery only after the original approved snapshot has been verified.
        // Never mutate post_media, Drive receipts, or the approved snapshot.
        if (companySheet && "IMAGE".equals(item.mediaType())) {
            String delivery = CompanyThreadsImageDelivery.boundedUrl(item.publicUrl());
            return mediaForm(new MediaItem(item.id(), delivery, item.sourceType()), child);
        }
        return mediaForm(item, child);
    }

    /** Omit the text parameter entirely for a captionless Company Sheet media post. */
    static String mediaCaptionForm(String text, boolean companySheet) {
        return companySheet && text.isBlank() ? "" : "&text=" + enc(text);
    }

    // Only tickets returned by CompanySheetDispatchGuard after snapshot verification.
    private static String ticketMediaForm(MediaItem item,boolean child,boolean companySheet,Map<UUID,String> tickets){
        String ticket=tickets.get(item.id());
        if(ticket==null)return containerMediaForm(item,child,companySheet);
        if(!companySheet)throw new IllegalArgumentException("Managed media requires Company guard");
        return ("VIDEO".equals(item.mediaType())?"media_type=VIDEO&video_url=":"media_type=IMAGE&image_url=")+enc(ticket)
                +(child?"&is_carousel_item=true":"");
    }
    private String createThreadsContainer(HttpClient http, String base, String token, String text, UUID jobId, int attempt, List<MediaItem> media, boolean sheetRun, String topicSuffix, boolean companySheet,Map<UUID,String> tickets) throws Exception {
        if (media.isEmpty()) {
            if (text == null || text.isBlank()) throw new IllegalArgumentException("Empty Threads text post");
            return requireContainerId(post(http, base + "/threads", "media_type=TEXT&text=" + enc(text) + topicSuffix, token, jobId, attempt));
        }
        if (media.size() == 1) {
            MediaItem item = media.getFirst();
            String body = ticketMediaForm(item, false, companySheet,tickets);
            return requireContainerId(post(http, base + "/threads", body + mediaCaptionForm(text, companySheet) + topicSuffix, token, jobId, attempt));
        }
        List<String> children = new ArrayList<>();
        for (MediaItem item : media) {
            String childId = requireContainerId(post(http, base + "/threads", ticketMediaForm(item, true, companySheet,tickets), token, jobId, attempt));
            log.info("[THREADS] Carousel child created | jobId={}, mediaId={}, childId={}", jobId, item.id(), childId);
            awaitContainerReady(http, childId, token, jobId, "VIDEO".equals(item.mediaType()) ? 60 : 6);
            children.add(childId);
        }
        // The last FINISHED response can precede availability of the child ID on
        // Meta's carousel-parent endpoint. No public post is created here.
        Thread.sleep(CAROUSEL_CHILD_SETTLE_MS);
        String parentForm = "media_type=CAROUSEL&children=" + enc(String.join(",", children)) + mediaCaptionForm(text, companySheet) + topicSuffix;
        boolean transientRetried = false;
        for (int parentTry = 1; parentTry <= CAROUSEL_PARENT_MAX_ATTEMPTS; parentTry++) {
            try {
                log.info("[THREADS] Creating carousel parent | jobId={}, attempt={}/{}, children={}", jobId, parentTry, CAROUSEL_PARENT_MAX_ATTEMPTS, children.size());
                return requireContainerId(post(http, base + "/threads", parentForm, token, jobId, attempt));
            } catch (ThreadsApiException | java.net.http.HttpTimeoutException ex) {
                boolean propagation = isCarouselChildPropagationError(ex);
                boolean transientFailure = sheetRun && isTransientContainerFailure(ex);
                if (!shouldRetryCarouselParent(ex, sheetRun, transientRetried, parentTry)) throw ex;
                if (transientFailure) transientRetried = true;
                long delayMs = 4000L * parentTry;
                log.warn("[THREADS] Retry carousel parent only | jobId={}, propagation={}, transient={}, attempt={}/{}, delayMs={}",
                        jobId, propagation, transientFailure, parentTry, CAROUSEL_PARENT_MAX_ATTEMPTS, delayMs);
                Thread.sleep(delayMs);
                // Never recreate children and NEVER call /threads_publish here.
                // A failed readiness recheck aborts safely to manual review.
                for (String childId : children) {
                    awaitContainerReady(http, childId, token, jobId, 3);
                }
            }
        }
        throw new IllegalStateException("Carousel parent attempts exhausted");
    }

    private static String requireContainerId(JsonNode response) {
        String id = response.path("id").asText("");
        if (!id.matches("[0-9]+")) throw new IllegalStateException("Threads container ID missing or invalid");
        return id;
    }

    private JsonNode post(HttpClient http, String url, String form, String token, UUID jobId, int attempt) throws Exception {
        String endpoint = URI.create(url).getPath();
        log.info("[THREADS] Sending request to {}", endpoint);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + token).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build();
        requireApprovedForPublish(jobId, attempt);
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            String errorCode = "UNKNOWN", errorSubcode = "UNKNOWN";
            try {
                JsonNode error = json.readTree(response.body()).path("error");
                errorCode = providerErrorNumber(error.path("code"));
                errorSubcode = providerErrorNumber(error.path("error_subcode"));
            } catch (Exception parseError) {
                log.warn("[THREADS] Unable to parse API error response");
            }
            log.error("[THREADS] API failed. endpoint={}, status={}, code={}, subcode={}", endpoint, response.statusCode(), ThreadsAccountHealth.numeric(errorCode), ThreadsAccountHealth.numeric(errorSubcode));
            throw new ThreadsApiException(endpoint, response.statusCode(), errorCode, errorSubcode);
        }
        log.info("[THREADS] Request successful. endpoint={}, status={}", endpoint, response.statusCode());
        return json.readTree(response.body());
    }

    private void requireApprovedForPublish(UUID jobId, int attempt) {
        Boolean approved = db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM publishing_jobs j
                    JOIN posts p ON p.id = j.post_id
                    JOIN social_accounts a ON a.id = j.social_account_id
                    WHERE j.id = ? AND j.status = 'PROCESSING' AND j.attempt_count = ?
                      AND j.locked_until > NOW() + INTERVAL '65 seconds'
                      AND p.status IN ('READY', 'SCHEDULED') AND p.approval_status = 'APPROVED'
                      AND a.platform = 'THREADS' AND a.status = 'CONNECTED'
                      AND a.token_expires_at>now() AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
                      AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                          AND h.state IN ('AUTH_INVALID','ACCESS_DENIED'))
                      AND a.workspace_id = p.workspace_id
                )
                """, Boolean.class, jobId, attempt);
        if (!Boolean.TRUE.equals(approved))
            throw new IllegalStateException("Threads publishing blocked: approval, account, job or remaining lease invalid");
    }


    public record RecoveryMatch(String id, String permalink, String timestamp, String mediaType,
                                boolean alreadyRecorded) {
    }

    public record RecoveryJob(UUID jobId, String status, String content, String startedAt,
                              String account, List<RecoveryMatch> matches) {
    }

    public record RecoveryReport(List<RecoveryJob> jobs, int scannedPosts, String message) {
    }

    private record RecoveryRow(UUID jobId, UUID accountId, String status, String content,
                               OffsetDateTime startedAt, String account) {
    }

    private record RemotePost(String id, String permalink, String timestamp, String text, String mediaType) {
    }

    // Read-only evidence collection. Never changes job status or submits media.
    public synchronized RecoveryReport inspectUncertainJobs(UUID workspaceId) {
        access.admin(workspaceId);
        var rows = db.query("""
                SELECT j.id, j.social_account_id, j.status, p.content, j.processing_started_at, a.display_name
                FROM publishing_jobs j JOIN posts p ON p.id=j.post_id
                JOIN social_accounts a ON a.id=j.social_account_id AND a.workspace_id=p.workspace_id
                WHERE p.workspace_id=? AND a.platform='THREADS' AND j.status IN ('NEEDS_REVIEW','PROCESSING')
                ORDER BY j.processing_started_at NULLS LAST,j.id LIMIT 101
                """, (rs, n) -> new RecoveryRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getString(4), rs.getObject(5, OffsetDateTime.class), rs.getString(6)), workspaceId);
        if (rows.isEmpty()) return new RecoveryReport(List.of(), 0, "Không có job Threads cần đối soát.");
        var accountIds = rows.stream().map(RecoveryRow::accountId).distinct().toList();
        if (rows.size() > 100 || accountIds.size() != 1)
            throw new ApiException(HttpStatus.CONFLICT, "Đối soát giới hạn một tài khoản và tối đa 100 job; cần kiểm tra quản trị.");
        UUID accountId = accountIds.getFirst();
        var account = accounts.findById(accountId).orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "Không tìm thấy tài khoản Threads"));
        if (account.tokenExpiresAt == null || !account.tokenExpiresAt.isAfter(OffsetDateTime.now()) || account.externalAccountId == null || !account.externalAccountId.matches("[0-9]+"))
            throw new ApiException(HttpStatus.CONFLICT, "Tài khoản Threads cần kiểm tra kết nối/token.");
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM social_accounts a WHERE a.id=? AND a.workspace_id=?
                  AND a.platform='THREADS' AND a.status='CONNECTED' AND a.token_expires_at>now()
                  AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                      AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')))
                """, Boolean.class, accountId, workspaceId)))
            throw new ApiException(HttpStatus.CONFLICT, "Tài khoản cần cấp quyền và xác minh lại trước khi đối soát API.");
        // Only query official own-posts endpoint; never follow arbitrary paging URLs.
        var posts = new java.util.LinkedHashMap<String, RemotePost>();
        boolean more = false;
        String warning = "";
        try {
            String token = decrypt(account.accessTokenEncrypted);
            String cursor = "";
            var seenCursors = new java.util.HashSet<String>();
            for (int page = 0; page < 8; page++) {
                String url = GRAPH_BASE + account.externalAccountId + "/threads?fields=id,text,permalink,timestamp,media_type&limit=50" + (cursor.isEmpty() ? "" : "&after=" + enc(cursor));
                var req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                        .header("Authorization", "Bearer " + token).GET().build();
                var response = routes.forAccount(accountId).send(req, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    JsonNode error = null;
                    try {
                        error = json.readTree(response.body()).path("error");
                    } catch (Exception ignored) { /* Only numeric diagnostics. */ }
                    ThreadsAccountHealth.rejected(db, accountId, account.lastConnectedAt, account.accessTokenEncrypted,
                            response.statusCode(), providerErrorNumber(error == null ? null : error.path("code")),
                            providerErrorNumber(error == null ? null : error.path("error_subcode")));
                    warning = "Meta trả HTTP " + response.statusCode() + "; dừng đọc, không suy ra bài chưa đăng.";
                    break;
                }
                JsonNode doc = json.readTree(response.body());
                if (!doc.path("data").isArray()) {
                    warning = "Meta không trả danh sách hợp lệ.";
                    break;
                }
                for (JsonNode item : doc.path("data")) {
                    String id = item.path("id").asText("");
                    String link = item.path("permalink").asText("");
                    if (id.matches("[0-9]+") && validRecoveryLink(link))
                        posts.putIfAbsent(id, new RemotePost(id, link, item.path("timestamp").asText(""), item.path("text").asText(""), item.path("media_type").asText("")));
                }
                more = !doc.path("paging").path("next").asText("").isBlank();
                if (!more) break;
                String next = doc.path("paging").path("cursors").path("after").asText("");
                if (next.isBlank() || next.equals(cursor) || next.length() > 2048 || !seenCursors.add(next)) {
                    warning = "Không thể tiếp tục phân trang Meta.";
                    break;
                }
                cursor = next;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warning = "Đối soát bị gián đoạn.";
        } catch (Exception e) {
            warning = "Không thể đọc Threads API. Kiểm tra kết nối và quyền đọc; không suy ra bài chưa đăng.";
        }
        var recorded = new java.util.HashSet<>(db.query("SELECT external_post_id FROM publishing_jobs WHERE social_account_id=? AND external_post_id IS NOT NULL", (rs, n) -> rs.getString(1), accountId));
        var result = new ArrayList<RecoveryJob>();
        for (var row : rows) {
            var matches = posts.values().stream().filter(p -> matchesRecovery(row.content(), row.startedAt(), p.text(), p.timestamp()))
                    .map(p -> new RecoveryMatch(p.id(), p.permalink(), p.timestamp(), p.mediaType(), recorded.contains(p.id()))).toList();
            result.add(new RecoveryJob(row.jobId(), row.status(), row.content(), row.startedAt() == null ? null : row.startedAt().toString(), row.account(), matches));
        }
        return new RecoveryReport(result, posts.size(), (warning.isEmpty() ? (more ? "Đã đọc tối đa 8 trang Meta; có thể còn bài cũ." : "Đã đọc danh sách Meta trong phạm vi cho phép.") : warning)
                + " Kết quả chỉ là ứng viên đối chiếu. Không tìm thấy không chứng minh chưa đăng. Không thay đổi trạng thái, không retry.");
    }

    static boolean validRecoveryLink(String link) {
        try {
            URI u = URI.create(link);
            return "https".equalsIgnoreCase(u.getScheme()) && u.getUserInfo() == null && u.getPort() == -1
                    && java.util.Set.of("threads.com", "www.threads.com", "threads.net", "www.threads.net").contains(u.getHost())
                    && u.getPath() != null && u.getPath().matches("/@[^/]+/post/[^/]+/?");
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean matchesRecovery(String expected, OffsetDateTime started, String actual, String timestamp) {
        if (expected == null || expected.isBlank() || started == null || !expected.equals(actual) || timestamp == null)
            return false;
        try {
            String iso = timestamp.replaceFirst("([+-][0-9]{2})([0-9]{2})$", "$1:$2");
            var posted = OffsetDateTime.parse(iso);
            return !posted.isBefore(started.minusMinutes(1));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String decrypt(String value) throws Exception {
        if (value == null || !value.startsWith("aesgcm:v1:"))
            throw new IllegalArgumentException("Encrypted Threads token missing");
        byte[] key = Base64.getDecoder().decode(tokenKey);
        if (key.length != 32) throw new IllegalArgumentException("Invalid Threads encryption key");
        byte[] packed = Base64.getDecoder().decode(value.substring("aesgcm:v1:".length()));
        if (packed.length < 29) throw new IllegalArgumentException("Encrypted token invalid");
        byte[] iv = Arrays.copyOfRange(packed, 0, 12);
        byte[] ciphertext = Arrays.copyOfRange(packed, 12, packed.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /**
     * Meta may report container FINISHED before it becomes visible to /threads_publish.
     * Delay then recheck via GET only. This does not publish or create new media.
     */
    private void settleContainerForPublish(HttpClient http, String creationId, String token, UUID jobId) throws Exception {
        long delayMs = Math.max(5000L, Math.min(publishSettleMs, 60000L));
        log.info("[THREADS] Waiting for Meta propagation before publish | jobId={}, " + "creationId={}, delayMs={}", jobId, creationId, delayMs);
        Thread.sleep(delayMs);
        awaitContainerReady(http, creationId, token, jobId, 3);
        log.info("[THREADS] Propagation readiness rechecked | jobId={}, creationId={}", jobId, creationId);
    }

    private void awaitContainerReady(HttpClient http, String creationId, String token, UUID jobId) throws Exception {
        awaitContainerReady(http, creationId, token, jobId, 6);
    }

    private void awaitContainerReady(HttpClient http, String creationId, String token, UUID jobId, int maxChecks) throws Exception {
        final long intervalMillis = 2000L;
        for (int check = 1; check <= maxChecks; check++) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id
                      WHERE j.id=? AND j.status='PROCESSING' AND a.platform='THREADS' AND a.status='CONNECTED'
                        AND a.token_expires_at>now() AND nullif(btrim(a.access_token_encrypted),'') IS NOT NULL
                        AND NOT EXISTS(SELECT 1 FROM threads_account_health_alerts h WHERE h.account_id=a.id
                            AND h.state IN ('AUTH_INVALID','ACCESS_DENIED')))
                    """, Boolean.class, jobId)))
                throw new IllegalStateException("Threads account access requires verification; no further container polling");
            JsonNode response = getContainerStatus(http, creationId, token);
            String state = response.path("status").asText("UNKNOWN");
            log.info("[THREADS] Container readiness | jobId={}, check={}/{}, state={}", jobId, check, maxChecks, state);
            switch (state) {
                case "FINISHED":
                    return;
                case "IN_PROGRESS":
                    if (check < maxChecks) {
                        Thread.sleep(intervalMillis);
                        continue;
                    }
                    throw new IllegalStateException("Threads container still IN_PROGRESS after " + maxChecks + " checks; no publish attempted");
                case "PUBLISHED":
                    throw new IllegalStateException("Threads container already PUBLISHED; do not publish again; verify externally");
                case "ERROR", "EXPIRED":
                    throw new IllegalStateException("Threads container status=" + state + "; no publish attempted; details=" + response.path("error_message").asText("not supplied"));
                default:
                    throw new IllegalStateException("Unexpected Threads container status=" + state + "; no publish attempted");
            }
        }
    }

    private JsonNode getContainerStatus(HttpClient http, String creationId, String token) throws Exception {
        String url = GRAPH_BASE + enc(creationId) + "?fields=id,status,error_message";
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token).GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            JsonNode error = null;
            try {
                error = json.readTree(response.body()).path("error");
            } catch (Exception ignored) { /* No raw provider body in diagnostics. */ }
            throw new ThreadsApiException("container status GET", response.statusCode(),
                    providerErrorNumber(error == null ? null : error.path("code")),
                    providerErrorNumber(error == null ? null : error.path("error_subcode")));
        }
        JsonNode result = json.readTree(response.body());
        log.info("[THREADS] Container status | creationId={}, status={}, error={}", creationId, result.path("status").asText("UNKNOWN"), result.path("error_message").asText(""));
        return result;
    }
}
