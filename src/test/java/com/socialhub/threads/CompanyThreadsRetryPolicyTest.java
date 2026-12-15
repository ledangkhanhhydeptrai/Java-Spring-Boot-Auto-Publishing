package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsRetryPolicyTest {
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
}
