package com.socialhub.threads;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** A single optional Threads topic, separate from the caption. */
final class ThreadsTopicTag {
    private ThreadsTopicTag() {}

    static String formSuffix(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String value = raw.strip();
        if (value.startsWith("#")) value = value.substring(1).strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > 50
                || value.indexOf('.') >= 0 || value.indexOf('&') >= 0
                || value.indexOf('#') >= 0 || value.codePoints().anyMatch(Character::isISOControl))
            return "";
        return "&topic_tag=" + URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
