package com.socialhub.threads;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

/** Verify first, then parse. Never log or persist raw signed payloads. */
final class ThreadsPrivacySignature {
    record Verified(String userId, Instant issuedAt, String fingerprint) {}
    private ThreadsPrivacySignature() {}

    static Verified verify(ObjectMapper json, String signed, String appId, String secret, Instant now) {
        if (signed == null || signed.length() > 8192 || secret == null || secret.isBlank()
                || appId == null || !appId.matches("[0-9]{1,64}")) throw invalid();
        try {
            String[] parts = signed.split("\\.", -1);
            if (parts.length != 2 || !parts[0].matches("[A-Za-z0-9_-]+={0,2}")
                    || !parts[1].matches("[A-Za-z0-9_-]+={0,2}")) throw invalid();
            byte[] provided = Base64.getUrlDecoder().decode(parts[0]);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(parts[1].getBytes(StandardCharsets.US_ASCII));
            if (provided.length != 32 || !MessageDigest.isEqual(provided, expected)) throw invalid();
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode body = json.readTree(payload);
            if (body == null || !body.isObject() || !"HMAC-SHA256".equals(body.path("algorithm").asText())) throw invalid();
            JsonNode id = body.path("user_id");
            String user = id.isTextual() || id.isIntegralNumber() ? id.asText() : "";
            if (!user.matches("[0-9]{1,255}")) throw invalid();
            if (body.has("app_id") && !appId.equals(body.path("app_id").asText())) throw invalid();
            JsonNode issued = body.path("issued_at");
            if (!issued.isIntegralNumber() || !issued.canConvertToLong()) throw invalid();
            Instant event = Instant.ofEpochSecond(issued.longValue());
            // Accept delayed delivery; deduplicate rather than rejecting a genuine old deletion request.
            if (event.isBefore(Instant.EPOCH) || event.isAfter(now.plusSeconds(300))) throw invalid();
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
            return new Verified(user, event, hash);
        } catch (Exception e) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid signed request"); }
}
