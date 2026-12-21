package com.socialhub.instagram;

import com.socialhub.media.drive.DriveTokenCipher;
import org.junit.jupiter.api.Test;
import java.util.Base64;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class InstagramPilotSafetyTest {
    static InstagramSettings config() {
        InstagramSettings s = new InstagramSettings();
        s.enabled = true;
        s.appId = "123";
        s.appSecret = "test-only";
        s.redirectUri = "https://example.test/api/instagram/oauth/callback";
        s.frontendReturnUrl = "https://example.test/instagram";
        s.stateSecret = "test-state-secret-not-for-production";
        s.tokenKey = Base64.getEncoder().encodeToString(new byte[32]);
        s.graphVersion = "v24.0";
        s.mediaHost = "res.cloudinary.com";
        return s;
    }

    @Test void configurationFailsClosedAndRequiresSeparatePublishOptIn() {
        InstagramSettings s = config();
        assertTrue(s.configured());
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> s.require(true));
        s.publishEnabled = true;
        assertDoesNotThrow(() -> s.require(true));
        s.enabled = false;
        assertFalse(s.configured());
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> s.require(false));
    }

    @Test void untrustedMediaAndProviderPathsAreRejected() {
        InstagramSettings s=config();
        assertTrue(s.allowedMedia("https://res.cloudinary.com/example/image/upload/example.jpg"));
        assertFalse(s.allowedMedia("http://res.cloudinary.com/example"));
        assertFalse(s.allowedMedia("https://res.cloudinary.com.evil.test/example"));
        assertFalse(s.allowedMedia("https://user@res.cloudinary.com/example"));
        assertThrows(IllegalStateException.class, () -> InstagramGraph.safeId("../media_publish"));
    }

    @Test void authorizationAndRestrictionErrorsHoldOnlyAffectedAccount() {
        assertTrue(new InstagramGraph.ProviderError(401,190,0).holdAccount());
        assertTrue(new InstagramGraph.ProviderError(400,1,2207051).holdAccount());
        assertTrue(new InstagramGraph.ProviderError(429,-1,-1).holdAccount());
        assertFalse(new InstagramGraph.ProviderError(400,100,0).holdAccount());
    }

    @Test void encryptionIsBoundToWorkspaceAndAccount() {
        DriveTokenCipher cipher=new DriveTokenCipher(config().tokenKey);
        UUID workspace=UUID.randomUUID(), account=UUID.randomUUID();
        String encoded=cipher.seal("test-token",workspace,account,"instagram-pilot");
        assertFalse(encoded.contains("test-token"));
        assertEquals("test-token",cipher.open(encoded,workspace,account,"instagram-pilot"));
        assertThrows(IllegalStateException.class, () -> cipher.open(encoded,UUID.randomUUID(),account,"instagram-pilot"));
        assertThrows(IllegalStateException.class, () -> cipher.open(encoded,workspace,UUID.randomUUID(),"instagram-pilot"));
    }
}
