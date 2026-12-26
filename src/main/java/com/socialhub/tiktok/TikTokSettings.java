
package com.socialhub.tiktok;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import com.socialhub.common.ApiException;

import java.net.URI;
import java.util.Base64;

@Component
final class TikTokSettings {

    static final long MAX_BYTES = 20L * 1024 * 1024;

    @Value("${app.tiktok.enabled:false}")
    boolean enabled;

    @Value("${app.tiktok.upload-enabled:false}")
    boolean uploadEnabled;

    @Value("${app.tiktok.request-publish-scope:false}")
    boolean requestPublishScope;

    @Value("${app.tiktok.direct-post-enabled:false}")
    boolean directPostEnabled;

    @Value("${app.tiktok.client-key:}")
    String clientKey;

    @Value("${app.tiktok.client-secret:}")
    String clientSecret;

    @Value("${app.tiktok.redirect-uri:}")
    String redirectUri;

    @Value("${app.tiktok.frontend-return-url:}")
    String frontendReturnUrl;

    @Value("${app.tiktok.token-key:}")
    String tokenKey;

    boolean configured() {
        try {
            URI callback = URI.create(redirectUri);
            URI frontend = URI.create(frontendReturnUrl);

            return enabled
                    && clientKey.matches("[A-Za-z0-9_-]{1,128}")
                    && !clientSecret.isBlank()
                    && Base64.getDecoder().decode(tokenKey).length == 32
                    && https(callback)
                    && https(frontend)
                    && callback.getHost().equalsIgnoreCase(frontend.getHost())
                    && callback.getRawQuery() == null
                    && frontend.getRawQuery() == null
                    && "/api/tiktok/oauth/callback".equals(callback.getPath())
                    && "/tiktok".equals(frontend.getPath());

        } catch (RuntimeException ex) {
            return false;
        }
    }

    static boolean https(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
                && uri.getHost() != null
                && uri.getPort() == -1
                && uri.getUserInfo() == null
                && uri.getFragment() == null;
    }

    boolean directPostAvailable() {
        return configured()
                && uploadEnabled
                && requestPublishScope
                && directPostEnabled;
    }

    void require(boolean send) {
        if (!configured() || (send && !uploadEnabled)) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "TikTok chưa bật hoặc chưa cấu hình"
            );
        }
    }

    void requireDirectPost() {
        if (!directPostAvailable()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "TikTok Direct Post chưa được bật"
            );
        }
    }

    String purpose(String tokenType) {
        return "tiktok:" + clientKey + ":" + tokenType;
    }
}
