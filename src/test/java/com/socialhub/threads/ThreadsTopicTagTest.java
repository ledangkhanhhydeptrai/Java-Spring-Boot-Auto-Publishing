package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ThreadsTopicTagTest {
    @Test void usesStandaloneParameter() {
        assertEquals("&topic_tag=viral", ThreadsTopicTag.formSuffix("viral"));
        assertEquals("&topic_tag=viral", ThreadsTopicTag.formSuffix(" #viral "));
    }
    @Test void prefersFAndFallsBackToBOnlyWhenFIsBlank() {
        assertEquals("&topic_tag=viral", ThreadsTopicTag.formSuffix("viral", "skincare"));
        assertEquals("&topic_tag=skincare", ThreadsTopicTag.formSuffix("  ", "skincare"));
        assertEquals("&topic_tag=skincare", ThreadsTopicTag.formSuffix(null, "skincare"));
        assertEquals("", ThreadsTopicTag.formSuffix("", ""));
        assertEquals("", ThreadsTopicTag.formSuffix(null, null));
        assertEquals("", ThreadsTopicTag.formSuffix("R&D", "skincare"));
        assertEquals("", ThreadsTopicTag.formSuffix("", "x".repeat(51)));
    }
    @Test void preservesUnicodeAndSpaces() {
        String form = ThreadsTopicTag.formSuffix("Học tiếng Anh");
        assertEquals("&topic_tag=Học tiếng Anh", URLDecoder.decode(form, StandardCharsets.UTF_8));
    }
    @Test void omitsAbsentOrInvalidTopic() {
        for (String value : new String[]{null, "", "  ", "#", "R&D", "a.b", "#one #two", "a\nb", "x".repeat(51)})
            assertEquals("", ThreadsTopicTag.formSuffix(value));
        assertEquals("&topic_tag=" + "x".repeat(50), ThreadsTopicTag.formSuffix("x".repeat(50)));
    }
}
