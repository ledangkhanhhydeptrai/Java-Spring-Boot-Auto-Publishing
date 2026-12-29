package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;

/** Only authenticated GETs to Meta. No retries, redirects, cross-app probes or raw diagnostics. */
final class ThreadsAnalyticsClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    enum State {
        OK, INSIGHTS_SCOPE_REQUIRED, GRANT_CHECK_REQUIRED, PROVIDER_REJECTED,
        RATE_LIMITED, TEMPORARY_UNAVAILABLE, METRICS_UNAVAILABLE
    }
    record Result(State state, ThreadsAnalyticsMetrics.Metrics metrics, long retryAfterSeconds) {
        Result(State state, ThreadsAnalyticsMetrics.Metrics metrics) { this(state, metrics, 0); }
    }
    record Verification(State state, long retryAfterSeconds) {}
    private record Reply(State state, JsonNode body, long retryAfterSeconds) {
        Reply(State state, JsonNode body) { this(state, body, 0); }
    }
    private final ObjectMapper json;

    ThreadsAnalyticsClient(ObjectMapper json) { this.json = json; }

    Verification verify(HttpClient http, ThreadsAppRegistry.App app, String subject, String token) {
        if (app == null || !numeric(subject) || token == null || token.isBlank())
            return new Verification(State.GRANT_CHECK_REQUIRED,0);
        var request = HttpRequest.newBuilder(URI.create("https://graph.threads.com/v1.0/debug_token"
                + "?access_token=" + encode("TH|" + app.id() + "|" + app.secret())
                + "&input_token=" + encode(token))).timeout(TIMEOUT).GET().build();
        Reply reply = send(http, request);
        State state = reply.state() == State.OK ? verifyScope(reply.body(), app.id(), subject) : reply.state();
        return new Verification(state,reply.retryAfterSeconds());
    }

    static State verifyScope(JsonNode body, String appId, String subject) {
        if (ThreadsReplyGrant.classify(body, appId, subject, false) != ThreadsReplyGrant.Outcome.VERIFIED)
            return State.GRANT_CHECK_REQUIRED;
        for (JsonNode scope : body.path("data").path("scopes"))
            if ("threads_manage_insights".equals(scope.asText())) return State.OK;
        return State.INSIGHTS_SCOPE_REQUIRED;
    }

    Result read(HttpClient http, String media, String token) {
        if (!numeric(media) || token == null || token.isBlank())
            return new Result(State.GRANT_CHECK_REQUIRED, null);
        var request = HttpRequest.newBuilder(URI.create("https://graph.threads.com/v1.0/" + media
                + "/insights?metric=" + ThreadsAnalyticsMetrics.QUERY))
                .timeout(TIMEOUT).header("Authorization", "Bearer " + token).GET().build();
        Reply reply = send(http, request);
        if (reply.state() != State.OK) return new Result(reply.state(), null, reply.retryAfterSeconds());
        var metrics = ThreadsAnalyticsMetrics.parse(reply.body());
        return metrics == null ? new Result(State.METRICS_UNAVAILABLE, null) : new Result(State.OK, metrics);
    }

    private Reply send(HttpClient http, HttpRequest request) {
        if (http.followRedirects() != HttpClient.Redirect.NEVER) return new Reply(State.GRANT_CHECK_REQUIRED, null);
        final HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Reply(State.TEMPORARY_UNAVAILABLE, null);
        } catch (IOException | RuntimeException e) {
            return new Reply(State.TEMPORARY_UNAVAILABLE, null);
        }
        JsonNode body = null;
        try { body = json.readTree(response.body()); }
        catch (IOException | RuntimeException ignored) { /* no provider bodies in logs */ }
        State state = classifyHttp(response.statusCode(), body);
        long retryAfter = state == State.RATE_LIMITED || state == State.TEMPORARY_UNAVAILABLE
                ? retryAfter(response.headers().firstValue("Retry-After").orElse("")) : 0;
        return new Reply(state, state == State.OK ? body : null, retryAfter);
    }

    static long retryAfter(String value) {
        try { return Math.max(0,Math.min(Integer.MAX_VALUE,Long.parseLong(value))); }
        catch (NumberFormatException ignored) {
            try {
                return Math.max(0,Math.min(Integer.MAX_VALUE,Duration.between(Instant.now(),
                        ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).getSeconds()+1));
            } catch (RuntimeException malformed) { return 0; }
        }
    }

    static State classifyHttp(int status, JsonNode body) {
        int code = body == null ? -1 : body.path("error").path("code").asInt(-1);
        int subcode = body == null ? -1 : body.path("error").path("error_subcode").asInt(-1);
        if (status == 401 || status == 403 || code == 10 || code == 190 || code == 200 || subcode == 2207051)
            return State.PROVIDER_REJECTED;
        if (status == 429 || code == 4 || code == 17 || code == 32 || code == 613)
            return State.RATE_LIMITED;
        if (status == 408 || (status >= 500 && status <= 599)) return State.TEMPORARY_UNAVAILABLE;
        if (status != 200 || !ThreadsReconnectIdentity.successfulObject(body)) return State.PROVIDER_REJECTED;
        return State.OK;
    }

    static boolean numeric(String id) { return id != null && id.matches("[0-9]{1,255}"); }

    static String decrypt(String value, String tokenKey) throws Exception {
        if (value == null || !value.startsWith("aesgcm:v1:")) throw new IllegalArgumentException("Missing token");
        byte[] packed = Base64.getDecoder().decode(value.substring("aesgcm:v1:".length()));
        byte[] key = Base64.getDecoder().decode(tokenKey);
        if (packed.length < 29 || key.length != 32) throw new IllegalArgumentException("Invalid token configuration");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, Arrays.copyOfRange(packed, 0, 12)));
        return new String(cipher.doFinal(Arrays.copyOfRange(packed, 12, packed.length)), StandardCharsets.UTF_8);
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
}
