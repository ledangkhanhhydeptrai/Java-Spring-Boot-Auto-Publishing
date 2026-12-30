package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsRetryPolicyTest {
    @Test void googleUnavailableIsRetryableOnlyWithExistingPrePublishGuard() {
        assertTrue(CompanyThreadsRetryPolicy.isRetryableGuardConflict("GOOGLE_UNAVAILABLE"));
        assertTrue(CompanyThreadsRetryPolicy.isRetryableGuardConflict("SOURCE_PAUSED_OR_NOT_READY"));
        for (String reason : new String[]{"GOOGLE_INTERRUPTED", "MEDIA_CHANGED", "SOURCE_OR_MEDIA_INVALID", "AUTH_INVALID", "UNKNOWN", null}) {
            assertFalse(CompanyThreadsRetryPolicy.isRetryableGuardConflict(reason));
        }
        boolean safe = CompanyThreadsRetryPolicy.isRetryableGuardConflict("GOOGLE_UNAVAILABLE");
        assertTrue(CompanyThreadsRetryPolicy.canRetry(true,false,safe,1));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,true,safe,1));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,false,safe,3));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(false,false,safe,1));
    }

    @Test void boundedOnlyBeforePublishAndOnlyForCompany() {
        assertTrue(CompanyThreadsRetryPolicy.canRetry(true,false,true,1));
        assertTrue(CompanyThreadsRetryPolicy.canRetry(true,false,true,2));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,false,true,3));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,true,true,1));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(false,false,true,1));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,false,false,1));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,false,true,0));
    }
    @Test void evidenceDoesNotTreatUnknownAsSafe() {
        assertTrue(CompanyThreadsRetryPolicy.EVIDENCE.contains("pa.status='FAILED'"));
        assertTrue(CompanyThreadsRetryPolicy.EVIDENCE.contains("done.status='SUCCESS'"));
        assertTrue(CompanyThreadsRetryPolicy.CLAIM.contains("j.next_retry_at<=now()"));
        assertTrue(CompanyThreadsRetryPolicy.GUARD.contains("j.attempt_count-1"));
        assertFalse(CompanyThreadsRetryPolicy.EVIDENCE.contains("UNKNOWN"));
    }
    @Test void legacyVideoRecoveryRequiresSeparateOperatorProofAndReview() {
        String proof = CompanyThreadsRetryPolicy.OPERATOR_EVIDENCE;
        assertTrue(proof.contains(CompanyThreadsRetryPolicy.OPERATOR_PROOF));
        assertTrue(proof.contains("pa.status='UNKNOWN'"));
        assertTrue(proof.contains("r.decision='CONFIRM_NOT_PUBLISHED'"));
        assertTrue(proof.contains("wm.role IN ('OWNER','ADMIN')"));
        assertTrue(proof.contains("j.attempt_count=1"));
        assertTrue(proof.contains("j.attempt_count=2"));
        assertFalse(proof.contains("j.attempt_count=3"));
        assertTrue(proof.contains("company_sheet_threads_parts"));
        assertTrue(proof.contains("company_sheet_receipt_writeback"));
        assertTrue(CompanyThreadsRetryPolicy.CLAIM.contains(proof));
        assertTrue(CompanyThreadsRetryPolicy.GUARD.contains(proof));
        assertFalse(CompanyThreadsRetryPolicy.EVIDENCE.contains(CompanyThreadsRetryPolicy.OPERATOR_PROOF));
    }
    @Test void terminalRecoveryIsSeparateAndBounded() {
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,false,true,3));
        assertFalse(CompanyThreadsRetryPolicy.canRetry(true,false,true,4));
        String proof=CompanyThreadsRetryPolicy.TERMINAL_AUTHORIZED;
        assertTrue(proof.contains("j.attempt_count=3"));
        assertTrue(proof.contains("j.attempt_count=4"));
        assertTrue(proof.contains("r.attempt_number=3"));
        assertTrue(proof.contains("wm.role IN ('OWNER','ADMIN')"));
        assertTrue(proof.contains("pa.status IN ('SUCCESS','UNKNOWN')"));
        assertTrue(proof.contains("pm.media_type IN ('IMAGE','VIDEO','REEL')"));
        assertTrue(CompanyThreadsRetryPolicy.CLAIM.contains(proof));
        assertTrue(CompanyThreadsRetryPolicy.GUARD.contains(proof));
    }

    @Test void guardRecheckSharesOneBudgetAcrossBothPhases() throws InterruptedException {
        var recheck=new CompanyThreadsRetryPolicy.GuardRecheck();
        var calls=new AtomicInteger();
        var waits=new AtomicInteger();
        assertEquals("verified", recheck.verify(() -> {
            if(calls.incrementAndGet()==1) throw new ApiException(HttpStatus.CONFLICT,"GOOGLE_UNAVAILABLE");
            return "verified";
        }, () -> true, waits::incrementAndGet));
        assertEquals(2,calls.get());
        assertEquals(1,waits.get());
        assertThrows(ApiException.class, () -> recheck.verify(() -> {
            calls.incrementAndGet();
            throw new ApiException(HttpStatus.CONFLICT,"SOURCE_PAUSED_OR_NOT_READY");
        }, () -> true, waits::incrementAndGet));
        assertEquals(3,calls.get());
        assertEquals(1,waits.get());
    }

    @Test void quotaAuthSnapshotAndLeaseDoNotCauseExtraReads() {
        for(var reason : new String[]{"GOOGLE_READ_DEFERRED","MEDIA_CHANGED","SOURCE_NOT_APPROVED",
                "CLAIM_ACCOUNT_CHANGED","CLAIM_SCOPE_CHANGED","GOOGLE_INTERRUPTED","SOURCE_AUTH_CHANGED"}) {
            var calls=new AtomicInteger();
            assertThrows(ApiException.class, () -> new CompanyThreadsRetryPolicy.GuardRecheck().verify(() -> {
                calls.incrementAndGet(); throw new ApiException(HttpStatus.CONFLICT,reason);
            }, () -> true, () -> fail("must not wait")));
            assertEquals(1,calls.get(),reason);
        }
        assertThrows(ApiException.class, () -> new CompanyThreadsRetryPolicy.GuardRecheck().verify(
                () -> {throw new ApiException(HttpStatus.FORBIDDEN,"GOOGLE_UNAVAILABLE");},
                () -> true, () -> fail("must not wait")));
        assertThrows(ApiException.class, () -> new CompanyThreadsRetryPolicy.GuardRecheck().verify(
                () -> {throw new ApiException(HttpStatus.CONFLICT,"GOOGLE_UNAVAILABLE");},
                () -> false, () -> fail("expired lease must not wait")));
        assertEquals(60, CompanyThreadsRetryPolicy.guardDeferSeconds("SOURCE_PAUSED_OR_NOT_READY"));
        assertEquals(120, CompanyThreadsRetryPolicy.guardDeferSeconds("GOOGLE_READ_DEFERRED"));
    }

    @Test void leaseAndInterruptAreCheckedBeforeSecondRead() {
        var leaseChecks=new AtomicInteger();
        var calls=new AtomicInteger();
        assertThrows(ApiException.class, () -> new CompanyThreadsRetryPolicy.GuardRecheck().verify(() -> {
            calls.incrementAndGet(); throw new ApiException(HttpStatus.CONFLICT,"GOOGLE_UNAVAILABLE");
        }, () -> leaseChecks.incrementAndGet()==1, () -> {}));
        assertEquals(1,calls.get());
        assertThrows(InterruptedException.class, () -> new CompanyThreadsRetryPolicy.GuardRecheck().verify(() -> {
            calls.incrementAndGet(); throw new ApiException(HttpStatus.CONFLICT,"GOOGLE_UNAVAILABLE");
        }, () -> true, () -> {throw new InterruptedException();}));
        assertEquals(2,calls.get());
    }
}
