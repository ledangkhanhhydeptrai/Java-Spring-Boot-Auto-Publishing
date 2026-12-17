package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** Fail-closed verification of a newly authorized token against the V85 publishing scope contract. */
final class ThreadsReplyGrant {
    private ThreadsReplyGrant() {}

    static boolean hasReplyGrant(JsonNode response, String appId, String externalId) {
        if (response == null) return false;
        JsonNode data = response.path("data");
        if (!data.path("is_valid").isBoolean() || !data.path("is_valid").booleanValue()
                || !appId.equals(data.path("app_id").asText())
                || !externalId.equals(data.path("user_id").asText())
                || !data.path("scopes").isArray()) return false;
        var scopes = new java.util.HashSet<String>();
        data.path("scopes").forEach(scope -> { if (scope.isTextual()) scopes.add(scope.asText()); });
        return scopes.containsAll(List.of("threads_basic", "threads_content_publish", "threads_manage_replies"));
    }

}
