package com.socialhub.instagram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

@Component
final class InstagramGraph {
    static final String SCOPE = "instagram_business_basic,instagram_business_content_publish";
    private final InstagramSettings settings;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();

    InstagramGraph(InstagramSettings settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
    }

    record Authorized(String externalId, String username, String token, long expiresIn) {
        @Override public String toString() { return "Authorized[redacted]"; }
    }
    static final class ProviderError extends RuntimeException {
        final int http;
        final int code;
        final int subcode;
        ProviderError(int http, int code, int subcode) {
            super("Instagram API HTTP " + http + " code=" + code + " subcode=" + subcode);
            this.http = http;
            this.code = code;
            this.subcode = subcode;
        }
        boolean holdAccount() {
            return http == 401 || http == 403 || http == 429 || code == 190 || subcode == 2207051;
        }
    }

    Authorized authorize(String code) {
        JsonNode shortToken = request("https://api.instagram.com/oauth/access_token", null,
                Map.of("client_id", settings.appId, "client_secret", settings.appSecret,
                        "grant_type", "authorization_code", "redirect_uri", settings.redirectUri, "code", code));
        String shortAccess = required(shortToken, "access_token");
        JsonNode longToken = request("https://graph.instagram.com/access_token?" + form(Map.of(
                "grant_type", "ig_exchange_token", "client_secret", settings.appSecret, "access_token", shortAccess)),
                null, null);
        String token = required(longToken, "access_token");
        long expires = longToken.path("expires_in").asLong(0);
        if (expires <= 0 || expires > 90L * 24 * 3600) throw new IllegalStateException("Invalid token lifetime");
        JsonNode me = get("me", "user_id,username", token);
        return new Authorized(id(me, "user_id"), required(me, "username"), token, expires);
    }

    String create(String account, String token, String caption, String type, String url) {
        String external = safeId(account);
        Map<String, String> params = "VIDEO".equals(type)
                ? Map.of("media_type", "REELS", "video_url", url, "caption", caption)
                : Map.of("image_url", url, "caption", caption);
        return id(request(base() + external + "/media", token, params), "id");
    }

    String status(String container, String token) {
        return required(get(safeId(container), "status_code", token), "status_code");
    }

    String publish(String account, String container, String token) {
        return id(request(base() + safeId(account) + "/media_publish", token,
                Map.of("creation_id", safeId(container))), "id");
    }

    String permalink(String media, String token) {
        String link = required(get(safeId(media), "permalink", token), "permalink");
        URI uri = URI.create(link);
        if (!InstagramSettings.https(uri) || !("www.instagram.com".equalsIgnoreCase(uri.getHost())
                || "instagram.com".equalsIgnoreCase(uri.getHost()))) throw new IllegalStateException("Invalid permalink");
        return link;
    }

    private JsonNode get(String path, String fields, String token) {
        return request(base() + path + "?" + form(Map.of("fields", fields)), token, null);
    }
    private String base() { return "https://graph.instagram.com/" + settings.graphVersion + "/"; }

    private JsonNode request(String url, String bearer, Map<String, String> body) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15));
            if (bearer != null) b.header("Authorization", "Bearer " + bearer);
            if (body == null) b.GET();
            else b.header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(body)));
            HttpResponse<String> response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode parsed;
            try { parsed = json.readTree(response.body()); }
            catch (Exception ex) { throw new ProviderError(response.statusCode(), -1, -1); }
            if (parsed == null || response.statusCode() / 100 != 2 || parsed.has("error")) {
                JsonNode error = parsed == null ? json.createObjectNode() : parsed.path("error");
                throw new ProviderError(response.statusCode(), error.path("code").asInt(-1), error.path("error_subcode").asInt(-1));
            }
            return parsed;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Instagram request interrupted");
        } catch (IOException ex) {
            throw new IllegalStateException("Instagram transport failure");
        }
    }

    static String form(Map<String, String> data) {
        return data.entrySet().stream().map(e -> enc(e.getKey()) + "=" + enc(e.getValue())).collect(Collectors.joining("&"));
    }
    static String enc(String v) { return URLEncoder.encode(v, StandardCharsets.UTF_8); }
    private static String required(JsonNode data, String name) {
        String value = data.path(name).asText("");
        if (value.isBlank()) throw new IllegalStateException("Missing provider field: " + name);
        return value;
    }
    private static String id(JsonNode data, String field) { return safeId(required(data, field)); }
    static String safeId(String id) {
        if (!id.matches("[0-9]{1,64}")) throw new IllegalStateException("Invalid provider ID");
        return id;
    }
}
