
package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

@Service
public final class ThreadsRestrictionRecoveryService {

    private final JdbcTemplate db;
    private final AccessService access;
    private final TransactionTemplate tx;
    private final ThreadsPublishingService publishing;
    private final ThreadsRestrictionRetryGuard retryGuard;

    public ThreadsRestrictionRecoveryService(
            JdbcTemplate db,
            AccessService access,
            TransactionTemplate tx,
            ThreadsPublishingService publishing, ThreadsRestrictionRetryGuard retryGuard
    ) {
        this.db = db;
        this.access = access;
        this.tx = tx;
        this.publishing = publishing;
        this.retryGuard = retryGuard;
    }

    public record RecoveryResult(
            UUID accountId,
            String state,
            OffsetDateTime recoveredAt
    ) {
    }

    private static final class ConnectionSnapshot {

        final String externalId;
        final String encryptedToken;
        final OffsetDateTime connectedAt;
        final OffsetDateTime incidentAt;

        ConnectionSnapshot(
                String externalId,
                String encryptedToken,
                OffsetDateTime connectedAt,
                OffsetDateTime incidentAt
        ) {
            this.externalId = externalId;
            this.encryptedToken = encryptedToken;
            this.connectedAt = connectedAt;
            this.incidentAt = incidentAt;
        }
    }

    private java.util.List<UUID> lockRecoverableJobs(
            UUID accountId,
            OffsetDateTime incidentAt
    ) {
        var candidates = db.queryForList("""
                        SELECT j.id
                        FROM publishing_jobs j
                        JOIN publishing_attempts pa
                          ON pa.publishing_job_id=j.id
                         AND pa.attempt_number=j.attempt_count
                        WHERE j.social_account_id=?
                          AND j.status='FAILED'
                          AND j.attempt_count BETWEEN 1 AND 2
                          AND j.last_error=?
                          AND pa.started_at<=?
                          AND pa.finished_at IS NOT NULL
                          AND pa.finished_at<=now()
                          AND NOT EXISTS (
                              SELECT 1
                              FROM threads_restriction_retry_authorizations ra
                              WHERE ra.job_id=j.id
                                AND ra.attempt_number=j.attempt_count
                          )
                        ORDER BY j.id
                        FOR UPDATE OF j
                        """,
                UUID.class,
                accountId,
                CompanyThreadsRetryPolicy.RESTRICTION_ERROR,
                incidentAt
        );

        return candidates.stream()
                .filter(jobId ->
                        retryGuard.hasSafeAttempt(jobId, accountId))
                .toList();
    }

    private void authorizeRetry(
            UUID jobId,
            UUID accountId,
            OffsetDateTime incidentAt
    ) {
        if (!retryGuard.hasSafeAttempt(jobId, accountId)) {
            throw conflict(
                    "Job không còn đủ điều kiện retry an toàn."
            );
        }

        int authorized = db.update("""
                        INSERT INTO threads_restriction_retry_authorizations (
                            job_id,
                            attempt_number,
                            recovery_id
                        )
                        SELECT
                            j.id,
                            j.attempt_count,
                            rr.id
                        FROM publishing_jobs j
                        JOIN threads_restriction_recoveries rr
                          ON rr.account_id=j.social_account_id
                        JOIN publishing_attempts pa
                          ON pa.publishing_job_id=j.id
                         AND pa.attempt_number=j.attempt_count
                        WHERE j.id=?
                          AND j.social_account_id=?
                          AND j.status='FAILED'
                          AND j.last_error=?
                          AND rr.incident_at=?
                          AND rr.verified_at>=pa.finished_at
                          AND pa.started_at<=rr.incident_at
                        ON CONFLICT (job_id, attempt_number)
                        DO NOTHING
                        """,
                jobId,
                accountId,
                CompanyThreadsRetryPolicy.RESTRICTION_ERROR,
                incidentAt
        );

        if (authorized != 1) {
            throw conflict(
                    "Không thể cấp quyền retry cho job."
            );
        }
    }

    private void requeueAuthorizedJob(
            UUID jobId,
            UUID accountId
    ) {
        int updated = db.update("""
                        UPDATE publishing_jobs
                        SET status='PENDING',
                            last_error=?,
                            next_retry_at=clock_timestamp(),
                            processing_started_at=NULL,
                            locked_until=NULL
                        WHERE id=?
                          AND social_account_id=?
                          AND status='FAILED'
                          AND attempt_count BETWEEN 1 AND 2
                          AND last_error=?
                          AND external_post_id IS NULL
                          AND published_at IS NULL
                          AND published_url IS NULL
                        """,
                CompanyThreadsRetryPolicy.RESTRICTION_PROOF,
                jobId,
                accountId,
                CompanyThreadsRetryPolicy.RESTRICTION_ERROR
        );

        if (updated != 1) {
            throw conflict(
                    "Job đã thay đổi trong lúc phục hồi."
            );
        }

        db.update("""
                        DELETE FROM company_sheet_failure_writeback
                        WHERE job_id=?
                        """,
                jobId
        );
    }

    public RecoveryResult recover(
            UUID workspaceId,
            UUID accountId,
            OffsetDateTime expectedIncidentAt,
            boolean restrictionLiftedConfirmed,
            String evidence
    ) {
        access.admin(workspaceId);

        if (accountId == null
                || !restrictionLiftedConfirmed
                || expectedIncidentAt == null
                || evidence == null
                || evidence.isBlank()
                || evidence.length() > 2000) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Cần xác nhận Threads đã thực sự gỡ hạn chế "
                            + "và cung cấp bằng chứng kiểm tra."
            );
        }

        UUID actor = access.userId();
        String suppliedEvidence = evidence.strip();
        boolean numericEvidence = suppliedEvidence.matches("[0-9]{1,32}");

        if (!numericEvidence && ThreadsPublishingService.recoveryLinkKey(suppliedEvidence) == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Cần cung cấp link hoặc ID bài đăng Threads hợp lệ."
            );
        }
        var rows = db.query("""
                        SELECT
                            a.external_account_id,
                            a.access_token_encrypted,
                            a.last_connected_at,
                            h.changed_at
                        FROM social_accounts a
                        JOIN threads_account_health_alerts h
                            ON h.account_id=a.id
                        WHERE a.id=?
                          AND a.workspace_id=?
                          AND a.platform='THREADS'
                          AND a.status='CONNECTED'
                          AND a.token_expires_at>now()
                          AND a.external_account_id ~ '^[0-9]+$'
                          AND nullif(
                              btrim(a.access_token_encrypted), ''
                          ) IS NOT NULL
                          AND h.state='ACCESS_DENIED'
                          AND h.provider_subcode='2207051'
                          AND h.changed_at=?
                        """,
                (rs, n) -> new ConnectionSnapshot(
                        rs.getString("external_account_id"),
                        rs.getString("access_token_encrypted"),
                        rs.getObject(
                                "last_connected_at",
                                OffsetDateTime.class
                        ),
                        rs.getObject(
                                "changed_at",
                                OffsetDateTime.class
                        )
                ),
                accountId,
                workspaceId,
                expectedIncidentAt
        );

        if (rows.size() != 1) {
            throw conflict(
                    "Tài khoản hoặc trạng thái hạn chế đã thay đổi."
            );
        }

        ConnectionSnapshot snapshot = rows.getFirst();

        requireIdle(snapshot.externalId);

        // Verifies API connectivity only.
        // A successful quota request is NOT proof that
        // Threads has lifted its publishing restriction.
        var verification = publishing.verifyReauthorizedHealth(
                accountId,
                snapshot.externalId,
                snapshot.encryptedToken
        );

        if (verification.outcome()
                != ThreadsPublishingService.HealthAccess.VERIFIED) {

            throw conflict(
                    "Chưa xác minh được quyền truy cập Threads. "
                            + "Tài khoản vẫn bị giữ."
            );
        }
        // The own-posts endpoint proves account membership for link evidence.
        // Numeric evidence retains the existing direct owner verification.
        final String recoveryPostId = numericEvidence ? suppliedEvidence
                : publishing.resolveRecoveryPostLink(accountId, snapshot.externalId,
                        snapshot.encryptedToken, suppliedEvidence, snapshot.incidentAt);
        boolean postVerified = recoveryPostId != null && (!numericEvidence
                || publishing.verifyRecoveryPost(accountId, snapshot.externalId,
                        snapshot.encryptedToken, recoveryPostId, snapshot.incidentAt));

        if (!postVerified) {
            throw conflict(
                    "Không xác minh được bài đăng phục hồi. "
                            + "Tài khoản vẫn bị giữ."
            );
        }
        return tx.execute(status -> {

            access.admin(workspaceId);

            var locked = db.queryForList("""
                            SELECT id
                            FROM social_accounts
                            WHERE id=?
                              AND workspace_id=?
                              AND platform='THREADS'
                              AND status='CONNECTED'
                              AND token_expires_at>clock_timestamp()
                              AND external_account_id=?
                              AND access_token_encrypted=?
                              AND last_connected_at
                                  IS NOT DISTINCT FROM CAST(? AS timestamptz)
                            FOR UPDATE
                            """,
                    UUID.class,
                    accountId,
                    workspaceId,
                    snapshot.externalId,
                    snapshot.encryptedToken,
                    snapshot.connectedAt
            );

            if (locked.size() != 1) {
                throw conflict(
                        "Kết nối Threads đã thay đổi "
                                + "trong lúc xác minh."
                );
            }

            var incident = db.query("""
                            SELECT changed_at
                            FROM threads_account_health_alerts
                            WHERE account_id=?
                              AND state='ACCESS_DENIED'
                              AND provider_subcode='2207051'
                              AND changed_at=?
                            FOR UPDATE
                            """,
                    (rs, n) -> rs.getObject(
                            "changed_at",
                            OffsetDateTime.class
                    ),
                    accountId,
                    snapshot.incidentAt
            );

            if (incident.size() != 1) {
                throw conflict(
                        "Threads đã ghi nhận sự cố mới. "
                                + "Cần xác minh lại tài khoản."
                );
            }

            requireIdle(snapshot.externalId);

            int recorded = db.update("""
                            INSERT INTO threads_restriction_recoveries (
                                account_id,
                                incident_at,
                                verified_by,
                                verification_method,
                                evidence
                            )
                            VALUES (?, ?, ?, 'OPERATOR_VERIFIED', ?)
                            ON CONFLICT (account_id, incident_at)
                            DO NOTHING
                            """,
                    accountId,
                    snapshot.incidentAt,
                    actor,
                    "THREADS_POST_ID=" + recoveryPostId
            );

            if (recorded != 1) {
                throw conflict(
                        "Sự cố đã được xác nhận trước đó."
                );
            }

            // Record operator evidence without treating it
            // as independent provider verification.
            // Keep the publishing restriction until the
            // recovery authorization policy is completed.
            var recoverableJobs = lockRecoverableJobs(
                    accountId,
                    snapshot.incidentAt
            );

            for (UUID jobId : recoverableJobs) {
                authorizeRetry(
                        jobId,
                        accountId,
                        snapshot.incidentAt
                );

                requeueAuthorizedJob(
                        jobId,
                        accountId
                );
            }
            int recovered = db.update("""
                            UPDATE threads_account_health_alerts
                            SET state='RECOVERED',
                                http_status=NULL,
                                provider_code=NULL,
                                provider_subcode=NULL,
                                changed_at=clock_timestamp()
                            WHERE account_id=?
                              AND state='ACCESS_DENIED'
                              AND provider_subcode='2207051'
                              AND changed_at=?
                            """,
                    accountId,
                    snapshot.incidentAt
            );

            if (recovered != 1) {
                throw conflict(
                        "Trạng thái tài khoản đã thay đổi. "
                                + "Không thể hoàn tất phục hồi."
                );
            }

            OffsetDateTime recoveredAt = db.queryForObject("""
                            SELECT changed_at
                            FROM threads_account_health_alerts
                            WHERE account_id=?
                              AND state='RECOVERED'
                            """,
                    OffsetDateTime.class,
                    accountId
            );

            if (recoveredAt == null) {
                throw conflict("Không xác định được thời điểm phục hồi.");
            }
            return new RecoveryResult(
                    accountId,
                    "RECOVERED",
                    recoveredAt
            );
        });
    }

    private void requireIdle(String externalId) {

        boolean processing = Boolean.TRUE.equals(
                db.queryForObject("""
                                SELECT EXISTS (
                                    SELECT 1
                                    FROM publishing_jobs j
                                    JOIN social_accounts a
                                      ON a.id=j.social_account_id
                                    WHERE a.platform='THREADS'
                                      AND a.external_account_id=?
                                      AND j.status='PROCESSING'
                                )
                                """,
                        Boolean.class,
                        externalId
                )
        );

        if (processing) {
            throw conflict(
                    "Tài khoản còn bài đăng đang xử lý. "
                            + "Chưa thể xác nhận phục hồi an toàn."
            );
        }
    }

    private static ApiException conflict(String message) {
        return new ApiException(
                HttpStatus.CONFLICT,
                message
        );
    }
}
