package com.socialhub.instagram;

import com.socialhub.security.AccessService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/instagram/oauth")
public final class InstagramOAuthController {
    private static final String COOKIE = "socialhub_instagram_state";
    private final InstagramSettings settings;
    private final InstagramGraph graph;
    private final InstagramPilotService service;
    private final AccessService access;
    private final SecureRandom random = new SecureRandom();

    InstagramOAuthController(InstagramSettings settings, InstagramGraph graph, InstagramPilotService service, AccessService access) {
        this.settings = settings;
        this.graph = graph;
        this.service = service;
        this.access = access;
    }

    // Both endpoints require the current SocialHub authentication cookie, existing Spring Security
    // policy and workspace OWNER/ADMIN rights. No public OAuth route is introduced.
    @GetMapping("/start")
    public ResponseEntity<Void> start(@RequestParam UUID workspaceId, HttpServletResponse response) {
        access.admin(workspaceId);
        settings.require(false);
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        String payload = workspaceId + ":" + access.userId() + ":" + Instant.now().getEpochSecond()
                + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String state = encoded + "." + sign(encoded);
        cookie(response, state, 600);
        String url = "https://www.instagram.com/oauth/authorize?" + InstagramGraph.form(Map.of(
                "client_id", settings.appId, "redirect_uri", settings.redirectUri, "response_type", "code",
                "scope", InstagramGraph.SCOPE, "state", state, "force_authentication", "1"));
        return redirect(url);
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String error,
                                         HttpServletRequest request, HttpServletResponse response) {
        settings.require(false);
        String saved = null;
        Cookie[] cookies = request.getCookies();
        if (cookies != null) for (Cookie c : cookies) if (COOKIE.equals(c.getName())) saved = c.getValue();
        cookie(response, "", 0);
        if (state == null || state.length() > 1024 || saved == null || !equal(state, saved))
            return back(null, "invalid_state");
        UUID workspace;
        try {
            String[] signed = state.split("\\.", -1);
            if (signed.length != 2 || !equal(sign(signed[0]), signed[1])) return back(null, "invalid_state");
            String[] fields = new String(Base64.getUrlDecoder().decode(signed[0]), StandardCharsets.UTF_8).split(":", -1);
            if (fields.length != 4 || fields[3].isBlank()) return back(null, "invalid_state");
            long age = Instant.now().getEpochSecond() - Long.parseLong(fields[2]);
            if (age < 0 || age > 600 || !access.userId().equals(UUID.fromString(fields[1]))) return back(null, "invalid_state");
            workspace = UUID.fromString(fields[0]);
        } catch (RuntimeException ex) { return back(null, "invalid_state"); }
        access.admin(workspace);
        if (error != null || code == null || code.isBlank()) return back(workspace, "denied");
        try {
            InstagramGraph.Authorized result = graph.authorize(code);
            access.admin(workspace);
            service.saveAccount(workspace, result);
            return back(workspace, "connected");
        } catch (RuntimeException ex) {
            // Do not expose authorization code, token, upstream payload or secrets.
            return back(workspace, "connection_failed");
        }
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(settings.stateSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "OAuth state unavailable"); }
    }
    private static boolean equal(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
    private static void cookie(HttpServletResponse response, String value, int age) {
        response.addHeader("Set-Cookie", COOKIE + "=" + value +
                "; Path=/api/instagram/oauth; Max-Age=" + age + "; Secure; HttpOnly; SameSite=Lax");
    }
    private ResponseEntity<Void> back(UUID ws, String status) {
        return redirect(settings.frontendReturnUrl + "?instagram=" + status + (ws == null ? "" : "&workspaceId=" + ws));
    }
    private static ResponseEntity<Void> redirect(String url) {
        return ResponseEntity.status(HttpStatus.FOUND).header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer").location(URI.create(url)).build();
    }
}
