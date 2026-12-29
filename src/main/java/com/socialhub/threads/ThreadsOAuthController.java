package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.security.AccessService;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * Threads authorization-code OAuth. The callback is public but requires a signed, short-lived state and a matching HttpOnly cookie.
 */
@RestController
@RequestMapping("/api/threads/oauth")
public class ThreadsOAuthController {
    @org.springframework.beans.factory.annotation.Autowired
    public ThreadsOAuthController(AccessService access, SocialAccountRepository accounts,
                                  ObjectMapper json, ThreadsOAuthPermission permission,
                                  ThreadsTokenStorage storage, ThreadsAppRegistry apps,
                                  ThreadsAppAvailability availability) {
        this(access, accounts, json, permission, storage, apps, availability,
                HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    public ThreadsOAuthController(AccessService access, SocialAccountRepository accounts,
                                  ObjectMapper json, ThreadsOAuthPermission permission,
                                  ThreadsTokenStorage storage, ThreadsAppRegistry apps) {
        this(access, accounts, json, permission, storage, apps, null,
                HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    ThreadsOAuthController(AccessService access, SocialAccountRepository accounts,
                           ObjectMapper json, ThreadsOAuthPermission permission,
                           ThreadsTokenStorage storage, ThreadsAppRegistry apps, HttpClient http) {
        this(access, accounts, json, permission, storage, apps, null, http);
    }

    ThreadsOAuthController(AccessService access, SocialAccountRepository accounts,
                           ObjectMapper json, ThreadsOAuthPermission permission,
                           ThreadsTokenStorage storage, ThreadsAppRegistry apps,
                           ThreadsAppAvailability availability, HttpClient http) {
        this.http = http;
        this.access = access;
        this.accounts = accounts;
        this.json = json;
        this.permission = permission;
        this.storage = storage;
        this.apps = apps;
        this.availability = availability;
    }

    private static final String STATE_COOKIE = "threads_oauth_state";
    private static final long STATE_TTL_SECONDS = 600;
    private final AccessService access;
    private final SocialAccountRepository accounts;
    private final ObjectMapper json;
    private final SecureRandom random = new SecureRandom();
    private final HttpClient http;

    @Value("${app.threads.long-text.reply-scope-enabled:false}")
    private boolean replyScopeEnabled;

    @Value("${app.threads.analytics.oauth-app-ids:}")
    private String analyticsOAuthAppIds;

    private final ThreadsAppRegistry apps;
    private final ThreadsAppAvailability availability;
    @Value("${app.threads.new-oauth-technical-fallback.enabled:false}")
    private boolean newOAuthFallbackEnabled;
    @Value("${app.threads.redirect-uri:}")
    private String redirectUri;
    @Value("${app.threads.state-secret:}")
    private String stateSecret;
    @Value("${app.threads.token-key:}")
    private String tokenKey;
    @Value("${app.threads.frontend-return-url:http://localhost:5173/social-accounts}")
    private String frontendReturnUrl;

    @GetMapping("/start")
    public ResponseEntity<Void> start(@RequestParam UUID workspaceId,
                                      @RequestParam(required = false) String appKey, HttpServletResponse response) {
        return startFlow(workspaceId, null, appKey);
    }

    @GetMapping("/reconnect/start")
    public ResponseEntity<Void> reconnectStart(@RequestParam UUID workspaceId,
                                               @RequestParam UUID reconnectAccountId,
                                               @RequestParam(required = false) String appKey) {
        return startFlow(workspaceId, reconnectAccountId, appKey);
    }

    // Preserve direct Java callers; only the annotated method is an HTTP endpoint.
    public ResponseEntity<Void> reconnectStart(UUID workspaceId, UUID reconnectAccountId) {
        return reconnectStart(workspaceId, reconnectAccountId, null);
    }

    private ResponseEntity<Void> startFlow(UUID workspaceId, UUID reconnectAccountId, String appKey) {
        access.admin(workspaceId);
        checkConfig();
        ThreadsAppRegistry.App app;
        String targetFingerprint = "";
        if (reconnectAccountId != null) {
            if (!replyScopeEnabled) return back("reply_scope_disabled", workspaceId);
            var target = accounts.findByIdAndWorkspaceIdAndPlatform(reconnectAccountId, workspaceId, "THREADS").orElse(null);
            if (target == null) return back("account_missing", workspaceId);
            app = apps.forAccount(target).orElse(null);
            if (appKey != null) {
                var requested = apps.forNewGrant(appKey).orElse(null);
                if (requested == null) return back("account_app_unavailable", workspaceId);
                // App-scoped IDs are not evidence of cross-app identity. Never initiate
                // a replacement grant to escape a source app's restriction.
                if (app == null || !app.id().equals(requested.id()))
                    return back("cross_app_identity_review_required", workspaceId);
            }
            targetFingerprint = ThreadsReconnectIdentity.fingerprint(target);
            if (targetFingerprint == null) return back("account_missing", workspaceId);
        } else {
            app = apps.forNewGrant(appKey).orElse(null);
            // Ordinary Connect defaults to the configured primary, not the issuer
            // of whichever legacy row happens to be first. Explicit app selection
            // remains subject to issuer isolation and explicitly approved onboarding.
            var rows = accounts.findByWorkspaceIdAndPlatform(workspaceId, "THREADS");
            // Only an empty workspace's initial OAuth admission may choose a
            // backup app. Never reroute an existing account or retry a rejected callback.
            if (appKey == null && rows.isEmpty() && newOAuthFallbackEnabled && availability != null && app != null) {
                var backup=apps.forNewGrant("secondary").orElse(null);
                if (backup != null && availability.canFallbackNewOAuth(app.id(),backup.id()))
                    app=backup;
            }
            if (app != null && apps.isQuarantined(app.id())) return back("app_quarantined", workspaceId);
            if (app != null && !apps.workspaceAllowsNewGrant(workspaceId, rows, app.id()))
                return back("account_app_mismatch", workspaceId);
        }
        if (app == null) return back("account_app_unavailable", workspaceId);
        if (!apps.mayUse(app.id())) return back("app_quarantined", workspaceId);
        String nonce = randomString(32);
        String payload = workspaceId + ":" + access.userId() + ":" + Instant.now().getEpochSecond() + ":" + nonce
                + ":" + app.id() + ":" + targetFingerprint + ":" + (reconnectAccountId == null ? "" : reconnectAccountId);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String state = encoded + "." + sign(encoded);
        String bridge = URI.create(redirectUri).resolve("/api/threads/oauth/bridge").toString();
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(bridge + "?state=" + enc(state))).build();
    }

    @GetMapping("/bridge")
    public ResponseEntity<Void> bridge(@RequestParam String state, HttpServletResponse response) {
        checkConfig();
        OAuthState flow = readState(state);
        if (flow == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid OAuth state");
        if (flow.reconnectAccountId() != null && !replyScopeEnabled)
            return back("reply_scope_disabled", flow.workspaceId());
        if (!permission.canAdmin(flow.workspaceId(), flow.userId())) return back("access_denied");
        if (flow.reconnectAccountId() != null) {
            var target = accounts.findByIdAndWorkspaceIdAndPlatform(flow.reconnectAccountId(), flow.workspaceId(), "THREADS").orElse(null);
            if (target == null) return back("account_missing", flow.workspaceId());
            if (!apps.matches(target, flow.appId())) return back("account_app_mismatch", flow.workspaceId());
            if (!ThreadsReconnectIdentity.matches(target, flow.targetFingerprint()))
                return back("reconnect_target_changed", flow.workspaceId());
        }
        var app = apps.byId(flow.appId()).orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown OAuth app"));
        if (!apps.mayUse(app.id())) return back("app_quarantined", flow.workspaceId());
        // The workspace may have acquired a different issuer after start.
        // Recheck before redirecting to Meta; never mint a new conflicting grant.
        if (flow.reconnectAccountId() == null
                && !apps.workspaceAllowsNewGrantIssuers(flow.workspaceId(), accounts.findThreadsIssuers(flow.workspaceId()), app.id()))
            return back("account_app_mismatch", flow.workspaceId());
        addStateCookie(response, state, 600);
        String url = UriComponentsBuilder.fromUriString("https://threads.net/oauth/authorize")
                .queryParam("client_id", app.id()).queryParam("redirect_uri", redirectUri)
                .queryParam("scope", ThreadsAnalyticsMetrics.oauthScope(app.id(), analyticsOAuthAppIds, replyScopeEnabled))
                .queryParam("response_type", "code").queryParam("state", state)
                .build().encode().toUriString();
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(url)).build();
    }

    private record OAuthState(UUID workspaceId, UUID userId, UUID reconnectAccountId, long issuedAt, String appId, String targetFingerprint) {}

    private OAuthState readState(String state) {
        try {
            String[] parts = state.split("\\.", -1);
            if (parts.length != 2 || !MessageDigest.isEqual(sign(parts[0]).getBytes(StandardCharsets.UTF_8), parts[1].getBytes(StandardCharsets.UTF_8)))
                return null;
            String[] values = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8).split(":", -1);
            if (values.length != 7 || values[3].isBlank() || apps.byId(values[4]).isEmpty()) return null;
            long issued = Long.parseLong(values[2]);
            long now = Instant.now().getEpochSecond();
            if (issued < now - STATE_TTL_SECONDS || issued > now + STATE_TTL_SECONDS) return null;
            UUID target = values[6].isEmpty() ? null : UUID.fromString(values[6]);
            if (target == null ? !values[5].isEmpty() : !values[5].matches("[a-f0-9]{64}")) return null;
            return new OAuthState(UUID.fromString(values[0]), UUID.fromString(values[1]),
                    target, issued, values[4], values[5]);
        } catch (Exception e) {
            return null;
        }
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String error,
                                         HttpServletRequest request, HttpServletResponse response) {
        String cookie = null;
        if (request.getCookies() != null) for (Cookie c : request.getCookies())
            if (STATE_COOKIE.equals(c.getName())) cookie = c.getValue();
        addStateCookie(response, "", 0);
        if (state == null || cookie == null || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8), cookie.getBytes(StandardCharsets.UTF_8)))
            return back(error != null ? "denied" : "invalid_state");
        OAuthState flow = readState(state);
        if (flow == null) return back("invalid_state");
        UUID workspaceId = flow.workspaceId();
        UUID reconnectAccountId = flow.reconnectAccountId();
        try {
            // Recheck OWNER/ADMIN permission, including on the targeted reauthorization flow.
            if (!permission.canAdmin(workspaceId, flow.userId())) return back("access_denied");
            if (error != null || code == null || code.isBlank()) return back("denied", workspaceId);
            if (reconnectAccountId != null && !replyScopeEnabled) return back("reply_scope_disabled", workspaceId);
            var target = reconnectAccountId == null ? null
                    : accounts.findByIdAndWorkspaceIdAndPlatform(reconnectAccountId, workspaceId, "THREADS").orElse(null);
            if (reconnectAccountId != null && target == null) return back("account_missing", workspaceId);
            checkConfig();
            var app = apps.byId(flow.appId()).orElse(null);
            if (app == null || target != null && !apps.matches(target, app.id()))
                return back("account_app_mismatch", workspaceId);
            if (target != null && !ThreadsReconnectIdentity.matches(target, flow.targetFingerprint()))
                return back("reconnect_target_changed", workspaceId);
            if (!apps.mayUse(app.id())) return back("app_quarantined", workspaceId);
            // Recheck before exchanging an authorization code. Storage also
            // rechecks issuer compatibility under the existing workspace lock.
            if (reconnectAccountId == null
                    && !apps.workspaceAllowsNewGrantIssuers(workspaceId, accounts.findThreadsIssuers(workspaceId), app.id()))
                return back("account_app_mismatch", workspaceId);
            String appId = app.id(), appSecret = app.secret();
            String form = "client_id=" + enc(appId) + "&client_secret=" + enc(appSecret) + "&grant_type=authorization_code&redirect_uri=" + enc(redirectUri) + "&code=" + enc(code);
            HttpRequest exchange = HttpRequest.newBuilder(URI.create("https://graph.threads.net/oauth/access_token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .timeout(java.time.Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build();
            HttpResponse<String> result = http.send(exchange, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() / 100 != 2) return back("token_exchange_failed", workspaceId);
            JsonNode token = json.readTree(result.body());
            String accessToken = ThreadsReconnectIdentity.token(token);
            String exchangeSubject = ThreadsReconnectIdentity.subject(token, "user_id");
            long expiresIn = ThreadsReconnectIdentity.lifetime(token, 3600);
            if (accessToken == null) return back("token_missing", workspaceId);
            if (exchangeSubject == null) return back("token_subject_missing", workspaceId);
            if (expiresIn <= 0) return back("reply_token_invalid", workspaceId);
            if (target != null && !exchangeSubject.equals(target.externalAccountId))
                return back("account_mismatch", workspaceId);
            // Exchange only under this app. Do not fall back after an explicit provider rejection.
            String longUrl = UriComponentsBuilder.fromUriString("https://graph.threads.net/access_token")
                    .queryParam("grant_type", "th_exchange_token")
                    .queryParam("client_secret", appSecret)
                    .queryParam("access_token", accessToken).build().encode().toUriString();
            HttpResponse<String> longer = http.send(HttpRequest.newBuilder(URI.create(longUrl)).timeout(java.time.Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (longer.statusCode() / 100 != 2) return back("long_token_exchange_failed", workspaceId);
            JsonNode longJson = json.readTree(longer.body());
            String longToken = ThreadsReconnectIdentity.token(longJson);
            long expiresLong = ThreadsReconnectIdentity.lifetime(longJson, -1);
            if (longToken == null || expiresLong <= 0) return back("reply_token_invalid", workspaceId);
            if (longJson.has("user_id") && !exchangeSubject.equals(ThreadsReconnectIdentity.subject(longJson, "user_id")))
                return back("account_mismatch", workspaceId);
            accessToken = longToken;
            expiresIn = expiresLong;
            String meUrl = "https://graph.threads.net/v1.0/me"
                    + "?fields=id,username"
                    + "&access_token=" + enc(accessToken);

            HttpResponse<String> profile = http.send(
                    HttpRequest.newBuilder(URI.create(meUrl))
                            .timeout(java.time.Duration.ofSeconds(20))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );

            if (profile.statusCode() / 100 != 2) {
                JsonNode metaError = json.createObjectNode();

                try {
                    JsonNode body = json.readTree(profile.body());
                    if (body != null) {
                        metaError = body.path("error");
                    }
                } catch (Exception ignored) {
                    // Never log raw provider response.
                }

                org.slf4j.LoggerFactory
                        .getLogger(ThreadsOAuthController.class)
                        .warn(
                                "THREADS_PROFILE_FAILED http={} code={} subcode={} longTokenHttp={}",
                                profile.statusCode(),
                                metaError.path("code").asInt(-1),
                                metaError.path("error_subcode").asInt(-1),
                                longer.statusCode()
                        );

                return back("profile_failed", workspaceId);
            }
            JsonNode me = json.readTree(profile.body());
            String externalId = ThreadsReconnectIdentity.subject(me, "id");
            if (externalId == null) return back("profile_missing_id", workspaceId);
            if (!exchangeSubject.equals(externalId)) return back("account_mismatch", workspaceId);
            String name = me.path("username").isTextual() ? me.path("username").textValue() : externalId;
            if (reconnectAccountId != null) {
                if (!externalId.equals(target.externalAccountId)) return back("account_mismatch", workspaceId);
                if (expiresIn <= 0) return back("reply_token_invalid", workspaceId);
                var grant = ThreadsReplyGrant.verify(http, json, appId, appSecret, externalId, accessToken, true);
                if (!grant.verified()) {
                    org.slf4j.LoggerFactory.getLogger(ThreadsOAuthController.class).warn(
                            "THREADS_RECONNECT_VERIFY accountId={} outcome={} http={} code={} subcode={}",
                            reconnectAccountId, grant.outcome(), grant.http(), grant.code(), grant.subcode());
                    return back(grant.outcome().redirect, workspaceId);
                }
                if (!permission.canAdmin(workspaceId, flow.userId())) return back("access_denied");
                if (!storage.reconnect(workspaceId, reconnectAccountId, appId, externalId, name, accessToken, expiresIn, flow.issuedAt(), flow.targetFingerprint()))
                    return back("account_mismatch", workspaceId);
                return back("reauthorized", workspaceId);
            }
            if (expiresIn <= 0) return back("reply_token_invalid", workspaceId);
            // The code exchange is authenticated by the selected app; also prove
            // token ownership/subject and the granted scopes before persisting.
            var grant = ThreadsReplyGrant.verify(http, json, appId, appSecret, externalId, accessToken, true, replyScopeEnabled);
            if (!grant.verified()) return back(grant.outcome().redirect, workspaceId);
            if (!permission.canAdmin(workspaceId, flow.userId())) return back("access_denied");
            if (!storage.save(workspaceId, appId, externalId, name, accessToken, expiresIn, flow.issuedAt()))
                return back("account_app_mismatch", workspaceId);
            return back("connected", workspaceId);
        } catch (Exception e) {
            // Never include tokens, codes, secrets, or upstream response bodies in redirects.
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return back("connection_failed", workspaceId);
        }
    }

    private final ThreadsOAuthPermission permission;
    private final ThreadsTokenStorage storage;

    private void checkConfig() {
        if (apps.configured().isEmpty() || redirectUri.isBlank() || stateSecret.isBlank() || tokenKey.isBlank())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Threads OAuth environment variables are missing");
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(stateSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot sign OAuth state", e);
        }
    }

    private String randomString(int length) {
        byte[] b = new byte[length];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String enc(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private void addStateCookie(HttpServletResponse response, String value, int maxAge) {
        response.addHeader("Set-Cookie", STATE_COOKIE + "=" + value + "; Path=/api/threads/oauth; Max-Age=" + maxAge + "; HttpOnly; Secure; SameSite=Lax");
    }

    private ResponseEntity<Void> back(String status) {
        return back(status, null);
    }

    private ResponseEntity<Void> back(String status, UUID workspaceId) {
        String separator = frontendReturnUrl.contains("?") ? "&" : "?";
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(frontendReturnUrl + separator + "threads=" + enc(status)
                + (workspaceId == null ? "" : "&workspaceId=" + enc(workspaceId.toString())))).build();
    }
}
