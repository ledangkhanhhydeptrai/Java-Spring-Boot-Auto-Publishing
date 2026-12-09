package com.socialhub.threads;

import java.net.http.HttpTimeoutException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ThreadsPrePublishReliabilityTest {
    private static ThreadsPublishingService.ThreadsApiException api(String endpoint, int status) {
        return new ThreadsPublishingService.ThreadsApiException(endpoint, status, "UNKNOWN", "UNKNOWN");
    }

    @Test
    void classifiesOnlyScopedPrePublishTransientFailures() {
        for (int status : new int[]{500,502,503,504}) {
            var error = api("/v1.0/123/threads", status);
            assertTrue(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,false,error));
            assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,true,error));
            assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(false,true,false,error));
            assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,false,false,error));
            assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,false,api("/v1.0/123/threads_publish",status)));
        }
        var timeout = new HttpTimeoutException("timeout");
        assertTrue(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,false,timeout));
        assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,true,timeout));
        for (int status : new int[]{400,401,403,429}) {
            assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,false,api("/v1.0/123/threads",status)));
        }
        assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,false,new IllegalStateException("container already PUBLISHED")));
        assertFalse(ThreadsPublishingService.isSafeSheetContainerFailure(true,true,false,new InterruptedException()));
    }

    @Test
    void parentRetryIsBoundedAndOnlyForEligibleErrors() {
        var transientError = api("/v1.0/123/threads",500);
        assertTrue(ThreadsPublishingService.shouldRetryCarouselParent(transientError,true,false,1));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(transientError,true,true,2));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(transientError,true,false,3));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(transientError,false,false,1));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(api("/v1.0/123/threads_publish",500),true,false,1));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(api("/v1.0/123/threads",429),true,false,1));
        var propagation = new ThreadsPublishingService.ThreadsApiException("/v1.0/123/threads",400,"100","4279004");
        assertTrue(ThreadsPublishingService.shouldRetryCarouselParent(propagation,false,false,2));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(propagation,true,false,3));
        assertFalse(ThreadsPublishingService.shouldRetryCarouselParent(new ThreadsPublishingService.ThreadsApiException("/v1.0/123/threads_publish",400,"100","4279004"),true,false,1));
    }
}
