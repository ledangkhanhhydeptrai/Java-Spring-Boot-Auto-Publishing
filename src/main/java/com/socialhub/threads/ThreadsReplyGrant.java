package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.HashSet;

/**
 * One verification contract for OAuth and long-text publishing.
 * Only trust data from the authenticated Threads debugger, never a client-supplied payload.
 */
final class ThreadsReplyGrant {
    private ThreadsReplyGrant() {}
    private static final List<String> REQUIRED = List.of("threads_basic", "threads_content_publish", "threads_manage_replies");

    enum Outcome {
        VERIFIED("reauthorized"),
        MISSING_SCOPE("reply_permission_missing"),
        INVALID_TOKEN("reply_token_invalid"),
        IDENTITY_MISMATCH("reply_identity_mismatch"),
        UNEXPECTED_RESPONSE("reply_verification_response_invalid"),
        PROVIDER_REJECTED("reply_verification_rejected"),
        TEMPORARY_UNAVAILABLE("reply_verification_unavailable"),
        RATE_LIMITED("reply_verification_rate_limited"),
        CONFIG_MISSING("reply_verification_config_missing"),
        INTERRUPTED("reply_verification_unavailable");

        final String redirect;
        Outcome(String redirect) { this.redirect = redirect; }
    }

    record Verification(Outcome outcome, int http, int code, int subcode, String transportState) {
        Verification(Outcome outcome, int http, int code, int subcode) {
            this(outcome,http,code,subcode,null);
        }
        boolean verified() { return outcome == Outcome.VERIFIED; }
    }

    private static Verification result(Outcome outcome, int http) {
        return new Verification(outcome, http, -1, -1);
    }

    // The Threads debugger enforces that the authenticated app owns the inspected token.
    // Its documented response does not include app_id. If returned, still reject any mismatch.
    static Outcome classify(JsonNode response, String appId, String externalId) {
        return classify(response, appId, externalId, true);
    }

    static Outcome classify(JsonNode response, String appId, String externalId, boolean requireReply) {
        if (appId == null || appId.isBlank() || externalId == null || externalId.isBlank())
            return Outcome.CONFIG_MISSING;
        if (!ThreadsReconnectIdentity.successfulObject(response) || !response.path("data").isObject())
            return Outcome.UNEXPECTED_RESPONSE;
        JsonNode data = response.path("data");
        if (data.hasNonNull("error")) return Outcome.PROVIDER_REJECTED;
        JsonNode valid = data.path("is_valid");
        if (!valid.isBoolean()) return Outcome.UNEXPECTED_RESPONSE;
        if (!valid.booleanValue()) return Outcome.INVALID_TOKEN;
        if (data.has("app_id") && !appId.equals(data.path("app_id").asText()))
            return Outcome.IDENTITY_MISMATCH;
        if (data.has("type") && !"USER".equals(data.path("type").asText()))
            return Outcome.INVALID_TOKEN;
        if (!data.path("user_id").isTextual() && !data.path("user_id").isIntegralNumber())
            return Outcome.UNEXPECTED_RESPONSE;
        if (!externalId.equals(data.path("user_id").asText())) return Outcome.IDENTITY_MISMATCH;
        long now = Instant.now().getEpochSecond();
        for (String field : List.of("expires_at", "data_access_expires_at")) {
            if (!data.has(field)) continue;
            JsonNode expiry = data.path(field);
            if (!expiry.isIntegralNumber() || !expiry.canConvertToLong() || expiry.longValue() < 0)
                return Outcome.UNEXPECTED_RESPONSE;
            // Zero means no reported expiry; is_valid must still be true.
            if (expiry.longValue() > 0 && expiry.longValue() <= now) return Outcome.INVALID_TOKEN;
        }
        if (!data.path("scopes").isArray()) return Outcome.UNEXPECTED_RESPONSE;
        var scopes = new HashSet<String>();
        for (JsonNode scope : data.path("scopes")) {
            if (!scope.isTextual()) return Outcome.UNEXPECTED_RESPONSE;
            scopes.add(scope.asText());
        }
        return scopes.containsAll(requireReply ? REQUIRED : List.of("threads_basic", "threads_content_publish"))
                ? Outcome.VERIFIED : Outcome.MISSING_SCOPE;
    }

    static boolean hasReplyGrant(JsonNode response, String appId, String externalId) {
        return classify(response, appId, externalId) == Outcome.VERIFIED;
    }

    static Verification verify(HttpClient http, ObjectMapper json, String appId, String appSecret,
                               String externalId, String token, boolean retryTransient) {
        return verify(http, json, appId, appSecret, externalId, token, retryTransient, true);
    }

    static Verification verify(HttpClient http, ObjectMapper json, String appId, String appSecret,
                               String externalId, String token, boolean retryTransient, boolean requireReply) {
        if (appId == null || appId.isBlank() || appSecret == null || appSecret.isBlank()
                || externalId == null || externalId.isBlank())
            return result(Outcome.CONFIG_MISSING, -1);
        if (token == null || token.isBlank()) return result(Outcome.INVALID_TOKEN, -1);
        // Official Threads endpoint: access_token (app token) and input_token are required.
        // Never expose this URI, request, response body or exception message to logs or browser.
        var request = HttpRequest.newBuilder(URI.create("https://graph.threads.com/v1.0/debug_token"
                + "?access_token=" + encode("TH|" + appId + "|" + appSecret)
                + "&input_token=" + encode(token)))
                .timeout(Duration.ofSeconds(10)).GET().build();
        // Do not send a credential-bearing query through a redirect.
        if (http.followRedirects() != HttpClient.Redirect.NEVER) return result(Outcome.CONFIG_MISSING, -1);
        Verification attempt = send(http, json, request, appId, externalId, requireReply);
        if (retryTransient && attempt.outcome() == Outcome.TEMPORARY_UNAVAILABLE)
            return send(http, json, request, appId, externalId, requireReply);
        return attempt;
    }

    private static Verification send(HttpClient http, ObjectMapper json, HttpRequest request,
                                     String appId, String externalId, boolean requireReply) {
        final HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return result(Outcome.INTERRUPTED, -1);
        } catch (IOException e) {
            String state = ThreadsEgressRoutes.transportFailure(e);
            return new Verification(Outcome.TEMPORARY_UNAVAILABLE,
                    "PROXY_AUTH_REQUIRED".equals(state) ? 407 : -1,-1,-1,state);
        } catch (RuntimeException e) {
            return result(Outcome.UNEXPECTED_RESPONSE, -1);
        }
        int status = response.statusCode();
        // HTTP 407 is a proxy challenge, not an authenticated Meta grant response.
        // Never interpret a proxy's body as provider policy or authorization evidence.
        if (status == 407)
            return new Verification(Outcome.TEMPORARY_UNAVAILABLE,407,-1,-1,"PROXY_AUTH_REQUIRED");
        JsonNode body = null;
        try { body = json.readTree(response.body()); }
        catch (IOException | RuntimeException ignored) { /* Only sanitized numeric diagnostics. */ }
        JsonNode error = body == null ? null : body.path("error");
        int code = error == null ? -1 : error.path("code").asInt(-1);
        int subcode = error == null ? -1 : error.path("error_subcode").asInt(-1);
        Outcome outcome;
        // An explicit authorization/policy rejection must not become a retryable
        // outage just because the HTTP status is 5xx.
        if (code == 190 || code == 10 || code == 200 || subcode == 2207051)
            outcome = Outcome.PROVIDER_REJECTED;
        else if (status == 429 || code == 4 || code == 17 || code == 32 || code == 613)
            outcome = Outcome.RATE_LIMITED;
        else if (status == 408 || status >= 500 && status <= 599)
            outcome = Outcome.TEMPORARY_UNAVAILABLE;
        else if (status != 200 || error != null && !error.isMissingNode() && !error.isNull())
            outcome = Outcome.PROVIDER_REJECTED;
        else outcome = classify(body, appId, externalId, requireReply);
        return new Verification(outcome, status, code, subcode);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
