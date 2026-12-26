package com.socialhub.tiktok;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import javax.net.ssl.SSLException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
final class TikTokApi {
    private static final Logger LOG = LoggerFactory.getLogger(TikTokApi.class);
    static final String SCOPE = "user.info.basic,video.upload";
    private static final String BASE = "https://open.tiktokapis.com";
    private final TikTokSettings settings;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    TikTokApi(TikTokSettings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    record Tokens(String openId, String access, String refresh, long expires, long refreshExpires, Set<String> scopes) {
        @Override
        public String toString() {
            return "Tokens[redacted]";
        }
    }

    record Profile(String openId, String displayName) {
    }

    record Init(String publishId, String uploadUrl) {
        @Override
        public String toString() {
            return "Init[redacted]";
        }
    }

    record Status(String state, String reason, Long uploadedBytes) {
    }

    static final class UploadFailure extends RuntimeException {
        final String code;

        UploadFailure(String code) {
            super("TikTok upload: " + safeCode(code));
            this.code = safeCode(code);
        }
    }

    static final class ProviderError extends RuntimeException {
        final int status;
        final String code;

        ProviderError(int status, String code) {
            super("TikTok API HTTP " + status + " (" + safeCode(code) + ")");
            this.status = status;
            this.code = safeCode(code);
        }

        boolean authIssue() {
            return status == 401 || Set.of("invalid_grant", "access_token_invalid", "scope_not_authorized", "auth_removed").contains(code);
        }

        boolean postingHold() {
            return authIssue() || "spam_risk_user_banned_from_posting".equals(code);
        }

        boolean definiteInitFailure() {
            return status >= 400 && status < 500 && !"unknown_error".equals(code);
        }
    }

    static String safeCode(String value) {
        return value != null && value.matches("[a-zA-Z0-9_]{1,96}") ? value : "unknown_error";
    }

    String loginUrl(String state) {
        return "https://www.tiktok.com/v2/auth/authorize/?" + form(Map.of(
                "client_key", settings.clientKey, "scope", settings.requestPublishScope ? SCOPE + ",video.publish" : SCOPE, "response_type", "code",
                "redirect_uri", settings.redirectUri, "state", state));
    }

    Tokens exchange(String code) {
        return tokens(oauth("/v2/oauth/token/", Map.of("client_key", settings.clientKey,
                "client_secret", settings.clientSecret, "grant_type", "authorization_code",
                "code", code, "redirect_uri", settings.redirectUri)));
    }

    Tokens refresh(String refresh) {
        return tokens(oauth("/v2/oauth/token/", Map.of("client_key", settings.clientKey,
                "client_secret", settings.clientSecret, "grant_type", "refresh_token", "refresh_token", refresh)));
    }

    void revoke(String token) {
        oauth("/v2/oauth/revoke/", Map.of("client_key", settings.clientKey,
                "client_secret", settings.clientSecret, "token", token));
    }

    static Tokens tokens(JsonNode node) {
        Set<String> scopes = new HashSet<>(Arrays.asList(required(node, "scope", 2048).split(",")));
        if (!scopes.containsAll(Set.of("user.info.basic", "video.upload")))
            throw new ProviderError(401, "scope_not_authorized");
        return new Tokens(required(node, "open_id", 255), required(node, "access_token", 8192),
                required(node, "refresh_token", 8192), lifetime(node, "expires_in"), lifetime(node, "refresh_expires_in"), Set.copyOf(scopes));
    }

    static long lifetime(JsonNode node, String field) {
        JsonNode value = node.path(field);
        long seconds = value.asLong(0);
        if (!value.isIntegralNumber() || seconds <= 0 || seconds > 366L * 24 * 3600)
            throw new IllegalStateException("Invalid TikTok token lifetime");
        return seconds;
    }

    Profile profile(Tokens token) {
        JsonNode node = api("/v2/user/info/?fields=open_id,display_name", token.access(), null).path("user");
        String openId = required(node, "open_id", 255);
        if (!openId.equals(token.openId())) throw new IllegalStateException("TikTok identity mismatch");
        return new Profile(openId, required(node, "display_name", 255));
    }

    Init initialize(String token, long bytes) {
        JsonNode reply = api("/v2/post/publish/inbox/video/init/", token, Map.of(
                "source_info", Map.of("source", "FILE_UPLOAD", "video_size", bytes, "chunk_size", bytes, "total_chunk_count", 1)));
        return new Init(required(reply, "publish_id", 64), reply.path("upload_url").asText(""));
    }

    record CreatorInfo(String nickname, java.util.List<String> privacyOptions,
                       boolean commentDisabled, boolean duetDisabled, boolean stitchDisabled,
                       int maxVideoDurationSeconds) {
    }

    record DirectPostOptions(String title, String privacyLevel, boolean disableComment,
                             boolean disableDuet, boolean disableStitch,
                             boolean brandContent, boolean brandOrganic, boolean aiGenerated) {
    }

    CreatorInfo creatorInfo(String token) {
        JsonNode node = api("/v2/post/publish/creator_info/query/", token, Map.of());
        return parseCreatorInfo(node);
    }

    static CreatorInfo parseCreatorInfo(JsonNode node) {
        var options = new java.util.ArrayList<String>();
        JsonNode privacy = node.path("privacy_level_options");
        if (!privacy.isArray()) throw new IllegalStateException("Missing TikTok privacy options");
        for (JsonNode item : privacy) {
            if (!item.isTextual() || item.asText().isBlank())
                throw new IllegalStateException("Invalid TikTok privacy option");
            options.add(item.asText());
        }
        JsonNode duration = node.path("max_video_post_duration_sec");
        if (options.isEmpty() || !duration.isIntegralNumber() || !duration.canConvertToInt() || duration.intValue() <= 0)
            throw new IllegalStateException("Invalid TikTok creator capabilities");
        for (String field : java.util.List.of("comment_disabled", "duet_disabled", "stitch_disabled"))
            if (!node.path(field).isBoolean()) throw new IllegalStateException("Missing TikTok creator restriction");
        return new CreatorInfo(required(node, "creator_nickname", 255), java.util.List.copyOf(options),
                node.path("comment_disabled").booleanValue(), node.path("duet_disabled").booleanValue(),
                node.path("stitch_disabled").booleanValue(), duration.intValue());
    }
    // Transport only: callers must enforce granted scope, explicit creator consent,
    // durable reservation and fresh creator capabilities before invoking this method.

    Init initializeDirect(
            String token,
            long bytes,
            CreatorInfo creator,
            DirectPostOptions options) {

        settings.requireDirectPost();

        if (bytes <= 0 || bytes > TikTokSettings.MAX_BYTES
                || creator == null
                || options == null
                || options.title() == null
                || options.title().length() > 2200
                || !"SELF_ONLY".equals(options.privacyLevel())
                || !creator.privacyOptions().contains(options.privacyLevel())
                || (creator.commentDisabled() && !options.disableComment())
                || (creator.duetDisabled() && !options.disableDuet())
                || (creator.stitchDisabled() && !options.disableStitch())
                || (options.brandContent()
                && "SELF_ONLY".equals(options.privacyLevel()))) {

            throw new IllegalArgumentException(
                    "Invalid TikTok Direct Post options"
            );
        }

        JsonNode reply = api(
                "/v2/post/publish/video/init/",
                token,
                Map.of(
                        "post_info", Map.of(
                                "title", options.title(),
                                "privacy_level", options.privacyLevel(),
                                "disable_comment", options.disableComment(),
                                "disable_duet", options.disableDuet(),
                                "disable_stitch", options.disableStitch(),
                                "brand_content_toggle", options.brandContent(),
                                "brand_organic_toggle", options.brandOrganic(),
                                "is_aigc", options.aiGenerated()
                        ),
                        "source_info", Map.of(
                                "source", "FILE_UPLOAD",
                                "video_size", bytes,
                                "chunk_size", bytes,
                                "total_chunk_count", 1
                        )
                )
        );

        return new Init(
                required(reply, "publish_id", 64),
                reply.path("upload_url").asText("")
        );
    }

    static URI uploadUri(String value) {
        final URI uri;
        try {
            uri = URI.create(value);
        } catch (RuntimeException ex) {
            LOG.warn("[TIKTOK UPLOAD] endpointValidation=invalid_uri");
            throw new UploadFailure("invalid_upload_uri");
        }
        if (!approvedUploadUri(uri)) {
            // Never log the full URI, its path, query, userinfo or any signature.
            LOG.warn("[TIKTOK UPLOAD] endpointValidation=rejected endpointHost={} endpointPort={} https={} userInfoPresent={} fragmentPresent={}",
                    safeUploadHost(uri.getHost()), uri.getPort(), "https".equalsIgnoreCase(uri.getScheme()),
                    uri.getRawUserInfo() != null, uri.getRawFragment() != null);
            throw new UploadFailure("unapproved_upload_endpoint");
        }
        return uri;
    }

    static String safeUploadHost(String host) {
        if (host == null || host.length() > 253 ||
                !host.matches("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:[.][a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*"))
            return "invalid";
        return host.toLowerCase(Locale.ROOT);
    }

    static boolean approvedUploadUri(URI uri) {
        // The only source of this URL is the authenticated TikTok init response.
        // Preserve its signed URL verbatim; allow provider DNS subdomains and HTTPS only.
        String host = safeUploadHost(uri.getHost());
        return "https".equalsIgnoreCase(uri.getScheme())
                && host.endsWith(".tiktokapis.com")
                && (uri.getPort() == -1 || uri.getPort() == 443)
                && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                && (host.equalsIgnoreCase(uri.getRawAuthority()) ||
                (host + ":443").equalsIgnoreCase(uri.getRawAuthority()));
    }

    static HttpRequest uploadRequest(URI uri, byte[] bytes) {
        uploadUri(uri.toString());
        // The media transfer guide specifies a binary PUT with Content-Length.
        // BodyPublishers.ofByteArray supplies that length; do not set restricted headers.
        return HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(75))
                .header("Content-Type", "video/mp4")
                .header("Content-Range", "bytes 0-" + (bytes.length - 1) + "/" + bytes.length)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
    }

    void upload(URI uri, byte[] bytes) {
        HttpRequest request = uploadRequest(uri, bytes);
        LOG.info("[TIKTOK UPLOAD] endpointValidation=accepted endpointHost={} endpointPort={}",
                safeUploadHost(uri.getHost()), uri.getPort());
        final HttpResponse<Void> reply;
        try {
            reply = http.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new UploadFailure("upload_interrupted");
        } catch (IOException ex) {
            throw new UploadFailure(uploadTransportCode(ex));
        }
        if (reply.statusCode() != 201) throw new ProviderError(reply.statusCode(), "upload_not_confirmed");
    }

    static String uploadTransportCode(IOException ex) {
        // Inspect causes, never log exception messages: they may include signed URLs.
        Throwable cause = ex;
        for (int i = 0; cause != null && i < 8; i++, cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof java.nio.channels.UnresolvedAddressException)
                return "upload_dns_failure";
            if (cause instanceof SSLException) return "upload_tls_failure";
            if (cause instanceof HttpTimeoutException) return "upload_timeout";
        }
        if (ex instanceof ConnectException) return "upload_connect_failure";
        return "upload_io_failure";
    }

    Status status(String token, String publishId) {
        JsonNode node = api("/v2/post/publish/status/fetch/", token, Map.of("publish_id", publishId));
        return new Status(required(node, "status", 64), safeCode(node.path("fail_reason").asText("")), uploadedBytes(node));
    }

    static Long uploadedBytes(JsonNode node) {
        JsonNode value = node.path("uploaded_bytes");
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                ? value.longValue() : null;
    }

    static String localState(String provider) {
        return switch (provider) {
            case "PROCESSING_UPLOAD", "PROCESSING_DOWNLOAD" -> "PROCESSING";
            case "SEND_TO_USER_INBOX" -> "INBOX";
            case "PUBLISH_COMPLETE" -> "PUBLISHED";
            case "FAILED" -> "FAILED";
            default -> "NEEDS_REVIEW";
        };
    }

    private JsonNode oauth(String path, Map<String, String> fields) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(fields))).build();
        HttpResponse<String> response = send(request);
        if ("/v2/oauth/revoke/".equals(path) && response.statusCode() / 100 == 2 && response.body().isBlank())
            return json.createObjectNode();
        JsonNode reply = parse(response);
        if (response.statusCode() / 100 != 2 || reply.hasNonNull("error"))
            throw new ProviderError(response.statusCode(), reply.path("error").asText(""));
        return reply;
    }

    private JsonNode api(String path, String token, Map<String, ?> fields) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(BASE + path)).timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token);
        try {
            if (fields == null) request.GET();
            else request.header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(fields)));
        } catch (IOException ex) {
            throw new IllegalStateException("TikTok request encoding failed");
        }
        HttpResponse<String> response = send(request.build());
        JsonNode reply = parse(response);
        String error = reply.path("error").path("code").asText("");
        if (response.statusCode() / 100 != 2 || !"ok".equals(error))
            throw new ProviderError(response.statusCode(), error);
        return reply.path("data");
    }

    private JsonNode parse(HttpResponse<String> response) {
        try {
            JsonNode result = json.readTree(response.body());
            if (result == null || !result.isObject()) throw new IllegalStateException();
            return result;
        } catch (Exception ex) {
            throw new ProviderError(response.statusCode(), "unknown_error");
        }
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("TikTok transport interrupted");
        } catch (IOException ex) {
            throw new IllegalStateException("TikTok transport failure");
        }
    }

    static String required(JsonNode node, String field, int max) {
        JsonNode value = node.path(field);
        String text = value.asText("");
        if (!value.isTextual() || text.isBlank() || text.length() > max)
            throw new IllegalStateException("Missing or invalid TikTok field: " + field);
        return text;
    }

    static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
