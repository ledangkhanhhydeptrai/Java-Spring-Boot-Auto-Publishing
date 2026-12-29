package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Lifetime metrics for a root Threads media object. Missing is never zero. */
public final class ThreadsAnalyticsMetrics {
    static final String QUERY = "views,likes,replies,reposts,quotes,shares";
    private static final Set<String> NAMES = Set.of("views", "likes", "replies", "reposts", "quotes", "shares");
    public enum Sort { ENGAGEMENT, LIKES, REPLIES, REPOSTS, QUOTES, SHARES, VIEWS }

    public record Metrics(Long views, Long likes, Long replies, Long reposts, Long quotes, Long shares) {
        // Comparable core interaction count. Shares are separate (not equivalent to reposts).
        public Long engagement() {
            if (likes == null || replies == null || reposts == null || quotes == null) return null;
            try {
                return Math.addExact(Math.addExact(likes, replies), Math.addExact(reposts, quotes));
            } catch (ArithmeticException overflow) {
                return null;
            }
        }
        Long value(Sort sort) {
            return switch (sort) {
                case ENGAGEMENT -> engagement();
                case LIKES -> likes;
                case REPLIES -> replies;
                case REPOSTS -> reposts;
                case QUOTES -> quotes;
                case SHARES -> shares;
                case VIEWS -> views;
            };
        }
    }

    static Metrics parse(JsonNode response) {
        if (!ThreadsReconnectIdentity.successfulObject(response) || !response.path("data").isArray())
            return null;
        Map<String, Long> found = new HashMap<>();
        for (JsonNode entry : response.path("data")) {
            String name = entry.path("name").asText("");
            if (!NAMES.contains(name)) continue;
            if (found.containsKey(name) || entry.hasNonNull("error")) return null;
            if (entry.has("period") && !"lifetime".equals(entry.path("period").asText())) return null;
            Long total = integer(entry.path("total_value").path("value"));
            JsonNode values = entry.path("values");
            Long single = values.isArray() && values.size() == 1 ? integer(values.get(0).path("value")) : null;
            if (total != null && single != null && !total.equals(single)) return null;
            found.put(name, total != null ? total : single);
        }
        if (found.values().stream().noneMatch(v -> v != null)) return null;
        return new Metrics(found.get("views"), found.get("likes"), found.get("replies"),
                found.get("reposts"), found.get("quotes"), found.get("shares"));
    }

    private static Long integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                ? value.longValue() : null;
    }

    /** Approval is explicitly per issuer; default blank retains the old OAuth scope. */
    static String oauthScope(String appId, String approvedAppIds, boolean replyScope) {
        String base = replyScope ? "threads_basic,threads_content_publish,threads_manage_replies"
                : "threads_basic,threads_content_publish";
        if (appId == null || !appId.matches("[0-9]{1,64}") || approvedAppIds == null) return base;
        for (String value : approvedAppIds.split(",", -1)) {
            if (appId.equals(value.trim())) return base + ",threads_manage_insights";
        }
        return base;
    }
}
