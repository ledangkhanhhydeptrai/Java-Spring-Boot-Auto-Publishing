package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import com.socialhub.socialaccount.entity.SocialAccount;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;

/** Same-issuer proof only. No username or cross-app ID equivalence inference. */
final class ThreadsReconnectIdentity {
    private ThreadsReconnectIdentity() {}

    static boolean successfulObject(JsonNode response) {
        return response != null && response.isObject() && !response.hasNonNull("error");
    }

    static String subject(JsonNode response, String field) {
        if (!successfulObject(response)) return null;
        JsonNode value = response.path(field);
        if (!value.isTextual() && !value.isIntegralNumber()) return null;
        String id = value.asText();
        return id.matches("[0-9]{1,255}") ? id : null;
    }

    static String token(JsonNode response) {
        if (!successfulObject(response)) return null;
        JsonNode value = response.path("access_token");
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    // The short-token exchange documents a one-hour lifetime without expires_in.
    // Long-token expiry, when issued, must be explicitly supplied by the provider.
    static long lifetime(JsonNode response, long missingDefault) {
        if (!successfulObject(response)) return -1;
        if (!response.has("expires_in")) return missingDefault;
        JsonNode v = response.path("expires_in");
        return v.isIntegralNumber() && v.canConvertToLong()
                && v.longValue() > 0 && v.longValue() <= 366L * 86400 ? v.longValue() : -1;
    }

    /** Binds the signed, short-lived OAuth state to the exact original local grant.
     * No plaintext credential, username or provider subject is copied into state. */
    static String fingerprint(SocialAccount a) {
        if (a == null || a.id == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            put(digest, a.id.toString());
            put(digest, a.platform);
            put(digest, a.status);
            put(digest, a.externalAccountId);
            put(digest, a.threadsOauthAppId);
            put(digest, a.accessTokenEncrypted);
            put(digest, instant(a.threadsOauthGrantStartedAt));
            put(digest, instant(a.lastConnectedAt));
            put(digest, instant(a.tokenExpiresAt));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
    static boolean matches(SocialAccount a, String expected) {
        String actual = fingerprint(a);
        return actual != null && expected != null && expected.matches("[a-f0-9]{64}")
                && MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII), expected.getBytes(StandardCharsets.US_ASCII));
    }
    private static String instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant().toString();
    }
    private static void put(MessageDigest digest, String value) {
        if (value == null) {
            digest.update(ByteBuffer.allocate(4).putInt(-1).array());
        } else {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            digest.update(bytes);
        }
    }
}
