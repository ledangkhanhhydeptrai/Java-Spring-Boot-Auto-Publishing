package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class ThreadsPrivacySignatureTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Instant NOW = Instant.ofEpochSecond(1798400000);
    static final String SECRET = "fixture-secret";
    static String signed(String body, String secret) throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String payload = encoder.encodeToString(body.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        return encoder.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)))+"."+payload;
    }
    static String body(String fields) {
        return "{\"algorithm\":\"HMAC-SHA256\",\"user_id\":\"12345\",\"issued_at\":1798400000"+fields+"}";
    }
    @Test void verifiesAuthenticRequestAndStableFingerprint() throws Exception {
        String request = signed(body(",\"app_id\":\"123\""),SECRET);
        var event = ThreadsPrivacySignature.verify(JSON,request,"123",SECRET,NOW);
        assertEquals("12345",event.userId());
        assertEquals(NOW,event.issuedAt());
        assertEquals(event,ThreadsPrivacySignature.verify(JSON,request,"123",SECRET,NOW.plusSeconds(86400)));
        assertEquals(64,event.fingerprint().length());
    }
    @Test void rejectsWrongSecretWrongAppMalformedAndFuture() throws Exception {
        String request = signed(body(",\"app_id\":\"123\""),SECRET);
        assertThrows(IllegalArgumentException.class,()->ThreadsPrivacySignature.verify(JSON,request,"123","other",NOW));
        assertThrows(IllegalArgumentException.class,()->ThreadsPrivacySignature.verify(JSON,request,"456",SECRET,NOW));
        assertThrows(IllegalArgumentException.class,()->ThreadsPrivacySignature.verify(JSON,request+"A","123",SECRET,NOW));
        assertThrows(IllegalArgumentException.class,()->ThreadsPrivacySignature.verify(JSON,"bad","123",SECRET,NOW));
        assertThrows(IllegalArgumentException.class,()->ThreadsPrivacySignature.verify(JSON,request,"123",SECRET,NOW.minusSeconds(301)));
        String invalid = signed("{\"algorithm\":\"HMAC-SHA256\",\"user_id\":\"12345\"}",SECRET);
        assertThrows(IllegalArgumentException.class,()->ThreadsPrivacySignature.verify(JSON,invalid,"123",SECRET,NOW));
    }
}
