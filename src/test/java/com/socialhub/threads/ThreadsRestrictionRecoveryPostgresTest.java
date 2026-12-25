package com.socialhub.threads;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreadsRestrictionRecoveryPostgresTest {

    private SingleConnectionDataSource dataSource;
    private JdbcTemplate db;
    private ThreadsRestrictionRecoveryService service;
    private ThreadsPublishingService publishing;

    private UUID workspaceId;
    private UUID actorId;
    private UUID accountId;
    private UUID otherAccountId;
    private UUID sourceId;

    private OffsetDateTime incidentAt;
    private OffsetDateTime connectedAt;

    private static final String ERROR =
            CompanyThreadsRetryPolicy.RESTRICTION_ERROR;

    private static final String PROOF =
            CompanyThreadsRetryPolicy.RESTRICTION_PROOF;

    @BeforeEach
    void setUp() {

        String url = System.getenv("TEST_DB_URL");

        assertNotNull(url, "TEST_DB_URL is required");

        assertEquals(
                "jdbc:postgresql://127.0.0.1:55499/socialhub_test",
                url,
                "Only isolated V99 PostgreSQL is allowed"
        );

        dataSource = new SingleConnectionDataSource(
                url,
                System.getenv("TEST_DB_USERNAME"),
                System.getenv("TEST_DB_PASSWORD"),
                true
        );

        db = new JdbcTemplate(dataSource);

        createFixtures();

        workspaceId = UUID.randomUUID();
        actorId = UUID.randomUUID();
        accountId = UUID.randomUUID();
        otherAccountId = UUID.randomUUID();
        sourceId = UUID.randomUUID();

        incidentAt = OffsetDateTime.now(ZoneOffset.UTC)
                .minusHours(1)
                .withNano(0);

        connectedAt = incidentAt.minusDays(1);

        AccessService access = mock(AccessService.class);

        when(access.userId()).thenReturn(actorId);

        publishing = mock(
                ThreadsPublishingService.class,
                RETURNS_DEEP_STUBS
        );

        when(publishing.verifyReauthorizedHealth(
                accountId,
                "123456789",
                "test-token"
        ).outcome()).thenReturn(
                ThreadsPublishingService.HealthAccess.VERIFIED
        );

        when(publishing.verifyRecoveryPost(
                accountId,
                "123456789",
                "test-token",
                "987654321",
                incidentAt
        )).thenReturn(true);

        TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(dataSource)
        );

        service = new ThreadsRestrictionRecoveryService(
                db,
                access,
                tx,
                publishing,
                new ThreadsRestrictionRetryGuard(db)
        );

        insertAccount(accountId, "123456789");
        insertAccount(otherAccountId, "222222222");

        insertAlert(accountId);
        insertAlert(otherAccountId);

        db.update("""
                        INSERT INTO workspace_members
                            (workspace_id,user_id,role)
                        VALUES (?,?,'ADMIN')
                        """,
                workspaceId,
                actorId
        );

        db.update("""
                        INSERT INTO company_sheet_sources
                            (id,workspace_id,target_platform)
                        VALUES (?,?,'THREADS')
                        """,
                sourceId,
                workspaceId
        );
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.destroy();
        }
    }

    @Test
    void recoversOnlyEligibleJob() {

        UUID safeJob = insertJob(accountId, 1, 2);
        UUID otherJob = insertJob(otherAccountId, 1, 3);
        UUID exhaustedJob = insertJob(accountId, 3, 4);
        UUID uncertainJob = insertJob(accountId, 2, 5);
        UUID receiptJob = insertJob(accountId, 1, 6);

        db.update("""
                        INSERT INTO publishing_attempts
                            (publishing_job_id,attempt_number,status,
                             error_message,started_at,finished_at)
                        VALUES (?,1,'UNKNOWN','Uncertain',?,?)
                        """,
                uncertainJob,
                incidentAt.minusMinutes(10),
                incidentAt.minusMinutes(9)
        );

        db.update("""
                        INSERT INTO company_sheet_receipt_writeback
                            (source_id,source_row_number,job_id)
                        VALUES (?,6,?)
                        """,
                sourceId,
                receiptJob
        );

        db.update("""
                        INSERT INTO company_sheet_failure_writeback
                            (source_id,source_row_number,job_id)
                        VALUES (?,2,?)
                        """,
                sourceId,
                safeJob
        );

        var result = recover();

        assertEquals(accountId, result.accountId());
        assertEquals("RECOVERED", result.state());
        assertNotNull(result.recoveredAt());

        assertEquals("RECOVERED", alertState(accountId));
        assertEquals("ACCESS_DENIED", alertState(otherAccountId));

        assertEquals("PENDING", jobStatus(safeJob));
        assertEquals("FAILED", jobStatus(otherJob));
        assertEquals("FAILED", jobStatus(exhaustedJob));
        assertEquals("FAILED", jobStatus(uncertainJob));
        assertEquals("FAILED", jobStatus(receiptJob));

        assertEquals(PROOF, db.queryForObject("""
                        SELECT last_error
                        FROM publishing_jobs
                        WHERE id=?
                        """,
                String.class,
                safeJob
        ));

        assertEquals(1, db.queryForObject("""
                        SELECT attempt_count
                        FROM publishing_jobs
                        WHERE id=?
                        """,
                Integer.class,
                safeJob
        ));

        assertEquals(1, count(
                "threads_restriction_recoveries"
        ));

        assertEquals(1, count(
                "threads_restriction_retry_authorizations"
        ));

        assertEquals(0, count(
                "company_sheet_failure_writeback"
        ));

        assertTrue(authorized(safeJob));
        assertFalse(authorized(otherJob));
        assertFalse(authorized(exhaustedJob));
        assertFalse(authorized(uncertainJob));
        assertFalse(authorized(receiptJob));
    }

    @Test
    void duplicateRecoveryIsRejected() {

        UUID job = insertJob(accountId, 1, 2);

        recover();

        assertThrows(
                ApiException.class,
                () -> recover()
        );

        assertEquals("PENDING", jobStatus(job));

        assertEquals(1, count(
                "threads_restriction_recoveries"
        ));

        assertEquals(1, count(
                "threads_restriction_retry_authorizations"
        ));
    }

    @Test
    void unverifiedPostKeepsAccountHeld() {

        UUID job = insertJob(accountId, 1, 2);

        when(publishing.verifyRecoveryPost(
                accountId,
                "123456789",
                "test-token",
                "987654321",
                incidentAt
        )).thenReturn(false);

        assertThrows(
                ApiException.class,
                () -> recover()
        );

        assertEquals("ACCESS_DENIED", alertState(accountId));
        assertEquals("FAILED", jobStatus(job));

        assertEquals(0, count(
                "threads_restriction_recoveries"
        ));

        assertEquals(0, count(
                "threads_restriction_retry_authorizations"
        ));
    }

    @Test
    void processingJobPreventsRecovery() {

        UUID job = insertJob(accountId, 1, 2);

        db.update("""
                        UPDATE publishing_jobs
                        SET status='PROCESSING'
                        WHERE id=?
                        """,
                job
        );

        assertThrows(
                ApiException.class,
                () -> recover()
        );

        assertEquals("ACCESS_DENIED", alertState(accountId));
        assertEquals("PROCESSING", jobStatus(job));

        assertEquals(0, count(
                "threads_restriction_recoveries"
        ));
    }

    @Test
    void rollbackRestoresAlertAndJob() {

        UUID job = insertJob(accountId, 1, 2);

        db.update("""
                        INSERT INTO company_sheet_failure_writeback
                            (source_id,source_row_number,job_id)
                        VALUES (?,2,?)
                        """,
                sourceId,
                job
        );

        // Force the final recovery update to fail after
        // authorization and requeue have been performed.
        db.execute("""
                ALTER TABLE threads_account_health_alerts
                ADD CONSTRAINT test_block_recovery
                CHECK (state <> 'RECOVERED')
                """);

        assertThrows(
                org.springframework.dao.DataAccessException.class,
                () -> recover()
        );

        assertEquals("ACCESS_DENIED", alertState(accountId));
        assertEquals("FAILED", jobStatus(job));

        assertEquals(ERROR, db.queryForObject("""
                        SELECT last_error
                        FROM publishing_jobs
                        WHERE id=?
                        """,
                String.class,
                job
        ));

        assertEquals(0, count(
                "threads_restriction_recoveries"
        ));

        assertEquals(0, count(
                "threads_restriction_retry_authorizations"
        ));

        assertEquals(1, count(
                "company_sheet_failure_writeback"
        ));
    }

    @Test
    void newRestrictionBlocksAuthorizedRetry() {

        UUID job = insertJob(accountId, 1, 2);

        recover();

        assertTrue(authorized(job));

        db.update("""
                        UPDATE threads_account_health_alerts
                        SET state='ACCESS_DENIED',
                            provider_subcode='2207051',
                            changed_at=clock_timestamp()
                        WHERE account_id=?
                        """,
                accountId
        );

        assertFalse(authorized(job));
    }

    @Test
    void claimedJobUsesPreviousAttemptAuthorization() {

        UUID job = insertJob(accountId, 1, 2);

        recover();

        db.update("""
                        UPDATE publishing_jobs
                        SET status='PROCESSING',
                            attempt_count=2
                        WHERE id=?
                        """,
                job
        );

        assertTrue(authorized(job));

        db.update("""
                        UPDATE publishing_jobs
                        SET attempt_count=3
                        WHERE id=?
                        """,
                job
        );

        assertFalse(authorized(job));
    }

    @Test
    void attemptAfterIncidentIsNotRequeued() {

        UUID job = insertJob(accountId, 1, 2);

        db.update("""
                        UPDATE publishing_attempts
                        SET started_at=?,
                            finished_at=?
                        WHERE publishing_job_id=?
                        """,
                incidentAt.plusMinutes(1),
                incidentAt.plusMinutes(2),
                job
        );

        var result = recover();

        assertEquals("RECOVERED", result.state());
        assertEquals("FAILED", jobStatus(job));

        assertEquals(0, count(
                "threads_restriction_retry_authorizations"
        ));
    }

    private ThreadsRestrictionRecoveryService.RecoveryResult recover() {

        return service.recover(
                workspaceId,
                accountId,
                incidentAt,
                true,
                "987654321"
        );
    }

    private void insertAccount(UUID id, String externalId) {

        db.update("""
                        INSERT INTO social_accounts (
                            id,workspace_id,platform,status,
                            external_account_id,access_token_encrypted,
                            last_connected_at,token_expires_at
                        )
                        VALUES (
                            ?,?,'THREADS','CONNECTED',
                            ?,'test-token',?,now()+interval '1 day'
                        )
                        """,
                id,
                workspaceId,
                externalId,
                connectedAt
        );
    }

    private void insertAlert(UUID id) {

        db.update("""
                        INSERT INTO threads_account_health_alerts (
                            account_id,state,http_status,
                            provider_code,provider_subcode,changed_at
                        )
                        VALUES (
                            ?,'ACCESS_DENIED',400,'1','2207051',?
                        )
                        """,
                id,
                incidentAt
        );
    }

    private UUID insertJob(
            UUID owner,
            int attempt,
            int row
    ) {

        UUID jobId = UUID.randomUUID();
        UUID postId = UUID.randomUUID();

        db.update("""
                        INSERT INTO publishing_jobs (
                            id,post_id,social_account_id,status,
                            attempt_count,last_error
                        )
                        VALUES (?,?,?,'FAILED',?,?)
                        """,
                jobId,
                postId,
                owner,
                attempt,
                ERROR
        );

        db.update("""
                        INSERT INTO publishing_attempts (
                            publishing_job_id,attempt_number,status,
                            error_message,started_at,finished_at
                        )
                        VALUES (?,?,'FAILED',?,?,?)
                        """,
                jobId,
                attempt,
                ERROR,
                incidentAt.minusMinutes(1),
                incidentAt.plusSeconds(1)
        );

        db.update("""
                        INSERT INTO company_sheet_draft_rows (
                            source_id,source_row_number,post_id
                        )
                        VALUES (?,?,?)
                        """,
                sourceId,
                row,
                postId
        );

        db.update("""
                        INSERT INTO company_sheet_dispatch_jobs (
                            job_id,source_id,source_row_number
                        )
                        VALUES (?,?,?)
                        """,
                jobId,
                sourceId,
                row
        );

        return jobId;
    }

    private String jobStatus(UUID jobId) {

        return db.queryForObject("""
                        SELECT status
                        FROM publishing_jobs
                        WHERE id=?
                        """,
                String.class,
                jobId
        );
    }

    private String alertState(UUID id) {

        return db.queryForObject("""
                        SELECT state
                        FROM threads_account_health_alerts
                        WHERE account_id=?
                        """,
                String.class,
                id
        );
    }

    private boolean authorized(UUID jobId) {

        return Boolean.TRUE.equals(db.queryForObject(
                """
                        SELECT EXISTS (
                            SELECT 1
                            FROM publishing_jobs j
                            WHERE j.id=?
                            AND (
                        """
                        + CompanyThreadsRetryPolicy.RESTRICTION_AUTHORIZED
                        + "))",
                Boolean.class,
                jobId
        ));
    }

    private int count(String table) {

        Integer result = db.queryForObject(
                "SELECT count(*) FROM " + table,
                Integer.class
        );

        assertNotNull(result);
        return result;
    }

    private void createFixtures() {

        db.execute("""
                CREATE TEMP TABLE social_accounts (
                    id uuid PRIMARY KEY,
                    workspace_id uuid NOT NULL,
                    platform text,
                    status text,
                    external_account_id text,
                    access_token_encrypted text,
                    last_connected_at timestamptz,
                    token_expires_at timestamptz
                )
                """);

        db.execute("""
                CREATE TEMP TABLE threads_account_health_alerts (
                    account_id uuid PRIMARY KEY,
                    state text,
                    http_status int,
                    provider_code text,
                    provider_subcode text,
                    changed_at timestamptz
                )
                """);

        db.execute("""
                CREATE TEMP TABLE publishing_jobs (
                    id uuid PRIMARY KEY,
                    post_id uuid NOT NULL,
                    social_account_id uuid NOT NULL,
                    status text,
                    attempt_count int,
                    last_error text,
                    external_post_id text,
                    published_url text,
                    published_at timestamptz,
                    next_retry_at timestamptz,
                    processing_started_at timestamptz,
                    locked_until timestamptz
                )
                """);

        db.execute("""
                CREATE TEMP TABLE publishing_attempts (
                    publishing_job_id uuid,
                    attempt_number int,
                    status text,
                    error_message text,
                    started_at timestamptz,
                    finished_at timestamptz,
                    PRIMARY KEY (
                        publishing_job_id,
                        attempt_number
                    )
                )
                """);

        db.execute("""
                CREATE TEMP TABLE workspace_members (
                    workspace_id uuid,
                    user_id uuid,
                    role text,
                    PRIMARY KEY(workspace_id,user_id)
                )
                """);

        db.execute("""
                CREATE TEMP TABLE company_sheet_sources (
                    id uuid PRIMARY KEY,
                    workspace_id uuid,
                    target_platform text
                )
                """);

        db.execute("""
                CREATE TEMP TABLE company_sheet_draft_rows (
                    source_id uuid,
                    source_row_number int,
                    post_id uuid,
                    hold_reason text,
                    PRIMARY KEY(source_id,source_row_number)
                )
                """);

        db.execute("""
                CREATE TEMP TABLE company_sheet_dispatch_jobs (
                    job_id uuid PRIMARY KEY,
                    source_id uuid,
                    source_row_number int
                )
                """);

        db.execute("""
                CREATE TEMP TABLE company_sheet_threads_parts (
                    job_id uuid
                )
                """);

        db.execute("""
                CREATE TEMP TABLE publishing_reviews (
                    publishing_job_id uuid
                )
                """);

        db.execute("""
                CREATE TEMP TABLE company_sheet_receipt_writeback (
                    source_id uuid,
                    source_row_number int,
                    job_id uuid,
                    PRIMARY KEY(source_id,source_row_number)
                )
                """);

        db.execute("""
                CREATE TEMP TABLE company_sheet_failure_writeback (
                    source_id uuid,
                    source_row_number int,
                    job_id uuid,
                    PRIMARY KEY(
                        source_id,source_row_number,job_id
                    )
                )
                """);

        db.execute("""
                CREATE TEMP TABLE threads_restriction_recoveries (
                    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    account_id uuid NOT NULL
                        REFERENCES social_accounts(id),
                    incident_at timestamptz NOT NULL,
                    verified_by uuid NOT NULL,
                    verification_method varchar(40) NOT NULL
                        CHECK (
                            verification_method='OPERATOR_VERIFIED'
                        ),
                    evidence text NOT NULL
                        CHECK (length(btrim(evidence))>0),
                    verified_at timestamptz NOT NULL DEFAULT now(),
                    UNIQUE(account_id,incident_at)
                )
                """);

        db.execute("""
                CREATE TEMP TABLE
                    threads_restriction_retry_authorizations (
                    job_id uuid NOT NULL
                        REFERENCES publishing_jobs(id)
                        ON DELETE CASCADE,
                    attempt_number int NOT NULL
                        CHECK (attempt_number BETWEEN 1 AND 2),
                    recovery_id uuid NOT NULL
                        REFERENCES threads_restriction_recoveries(id)
                        ON DELETE RESTRICT,
                    authorized_at timestamptz NOT NULL
                        DEFAULT clock_timestamp(),
                    PRIMARY KEY(job_id,attempt_number)
                )
                """);
    }
}