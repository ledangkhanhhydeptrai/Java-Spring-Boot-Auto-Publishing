package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.time.OffsetDateTime;
import static org.junit.jupiter.api.Assertions.*;

class ThreadsRecoveryLinkTest {
    @Test void canonicalizesOnlyTrustedLinks() {
        assertEquals("alice/Ab_C-1", ThreadsPublishingService.recoveryLinkKey(
                "https://www.threads.com/@Alice/post/Ab_C-1?x=1"));
        assertEquals("alice/Ab_C-1", ThreadsPublishingService.recoveryLinkKey(
                "https://threads.net/@alice/post/Ab_C-1/"));
        assertNotEquals("alice/Ab_C-1", ThreadsPublishingService.recoveryLinkKey(
                "https://threads.net/@alice/post/ab_C-1"));
    }

    @Test void rejectsUntrustedOrMalformedLinks() {
        for (String url : new String[]{
                "http://threads.com/@alice/post/abc",
                "https://threads.com.evil.test/@alice/post/abc",
                "https://evil.test@threads.com/@alice/post/abc",
                "https://threads.com:443/@alice/post/abc",
                "https://threads.com/@alice/post/abc/extra",
                "https://threads.com/@alice/post/%61bc",
                "https://threads.com/@alice"}) {
            assertNull(ThreadsPublishingService.recoveryLinkKey(url), url);
        }
    }

    @Test void validatesTimeAndMetaOffset() {
        var incident = OffsetDateTime.parse("2026-12-24T01:00:00Z");
        var now = incident.plusHours(2);
        assertTrue(ThreadsPublishingService.recoveryTimestampValid(
                "2026-12-24T02:00:00+0000", incident, now));
        assertTrue(ThreadsPublishingService.recoveryTimestampValid(
                "2026-12-24T02:00:00+00:00", incident, now));
        for (String time : new String[]{"", "invalid", "2026-12-24T01:00:00Z",
                "2026-12-24T00:59:59Z", "2026-12-24T03:00:01Z"}) {
            assertFalse(ThreadsPublishingService.recoveryTimestampValid(time, incident, now));
        }
    }
}
