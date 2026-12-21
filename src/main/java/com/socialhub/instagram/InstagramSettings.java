package com.socialhub.instagram;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.util.Base64;

@Component
final class InstagramSettings {
    @Value("${app.instagram.enabled:false}") boolean enabled;
    @Value("${app.instagram.publish-enabled:false}") boolean publishEnabled;
    @Value("${app.instagram.app-id:}") String appId;
    @Value("${app.instagram.app-secret:}") String appSecret;
    @Value("${app.instagram.login-config-id:}") String loginConfigId = "";
    @Value("${app.instagram.redirect-uri:}") String redirectUri;
    @Value("${app.instagram.frontend-return-url:}") String frontendReturnUrl;
    @Value("${app.instagram.state-secret:}") String stateSecret;
    @Value("${app.instagram.token-key:}") String tokenKey;
    @Value("${app.instagram.graph-version:}") String graphVersion;
    @Value("${app.instagram.media-host:}") String mediaHost;

    boolean configured() {
        try {
            URI redirect = URI.create(redirectUri);
            URI frontend = URI.create(frontendReturnUrl);
            return enabled && appId.matches("[0-9]+") && !appSecret.isBlank()
                    && (!unified() || loginConfigId.matches("[0-9]{1,64}"))
                    && stateSecret.length() >= 32 && Base64.getDecoder().decode(tokenKey).length == 32
                    && https(redirect) && https(frontend)
                    && redirect.getPath().equals("/api/instagram/oauth/callback")
                    && frontend.getPath().equals("/instagram")
                    && redirect.getRawQuery() == null && frontend.getRawQuery() == null
                    && graphVersion.matches("v[0-9]+\\.[0-9]+")
                    && mediaHost.matches("[A-Za-z0-9.-]+");
        } catch (RuntimeException ex) {
            return false;
        }
    }

    boolean unified() { return !loginConfigId.isBlank(); }

    // Prevent a credential from one login mode/app/config being sent to a different Graph API.
    String credentialPurpose() {
        return unified() ? "instagram-unified:" + appId + ":" + loginConfigId : "instagram-pilot";
    }

    static boolean https(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getUserInfo() == null && uri.getFragment() == null && uri.getPort() == -1;
    }

    void require(boolean publishing) {
        if (!configured() || (publishing && !publishEnabled))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Instagram pilot is disabled or not configured");
    }

    boolean allowedMedia(String url) {
        try {
            URI uri = URI.create(url);
            return https(uri) && mediaHost.equalsIgnoreCase(uri.getHost());
        } catch (RuntimeException ex) {
            return false;
        }
    }
}
