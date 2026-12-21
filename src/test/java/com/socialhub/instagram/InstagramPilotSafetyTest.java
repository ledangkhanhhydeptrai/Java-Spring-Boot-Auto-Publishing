package com.socialhub.instagram;

import com.socialhub.media.drive.DriveTokenCipher;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    @Test void unifiedLoginUsesConfigAndSignedStateButNoLegacyScope() {
        InstagramSettings s = config();
        s.loginConfigId = "987";
        assertTrue(s.configured());
        InstagramGraph graph = new InstagramGraph(s, new ObjectMapper());
        String url = graph.loginUrl("signed+state");
        assertTrue(url.startsWith("https://www.facebook.com/dialog/oauth?"));
        assertTrue(url.contains("config_id=987"));
        assertTrue(url.contains("state=signed%2Bstate"));
        assertTrue(url.contains("override_default_response_type=true"));
        assertFalse(url.contains("scope="));
        assertFalse(url.contains(s.appSecret));
        s.loginConfigId = "invalid";
        assertFalse(s.configured());
    }

    @Test void metadataRequiresAppValidityAndPublishingPermission() throws Exception {
        ObjectMapper m = new ObjectMapper();
        var grant = m.readTree("""
                {"app_id":"123","is_valid":true,"expires_at":0,
                "scopes":["instagram_basic","instagram_content_publish"]}
                """);
        assertEquals(60L*24*3600, InstagramGraph.verifiedLifetime(grant,"123",1000));
        assertThrows(IllegalStateException.class, () -> InstagramGraph.verifiedLifetime(grant,"321",1000));
        var expired = m.readTree("""
                {"app_id":"123","is_valid":true,"expires_at":1000,
                "scopes":["instagram_basic","instagram_content_publish"]}
                """);
        assertThrows(IllegalStateException.class, () -> InstagramGraph.verifiedLifetime(expired,"123",1000));
        var insufficient = m.readTree("""
                {"app_id":"123","is_valid":true,"expires_at":0,"scopes":["instagram_basic"]}
                """);
        assertThrows(IllegalStateException.class, () -> InstagramGraph.verifiedLifetime(insufficient,"123",1000));
    }

    @Test void pilotNeverChoosesAnAmbiguousInstagramAccount() throws Exception {
        ObjectMapper m = new ObjectMapper();
        var one = m.readTree("""
                {"data":[{"id":"123","username":"owner"}]}
                """);
        assertEquals("123",InstagramGraph.singleAccount(one).path("id").asText());
        var multiple = m.readTree("""
                {"data":[{"id":"123","username":"owner"},{"id":"456","username":"other"}]}
                """);
        var paged = m.readTree("""
                {"data":[{"id":"123","username":"owner"}],"paging":{"next":"https://example.test/next"}}
                """);
        assertThrows(InstagramGraph.AccountSelectionRequired.class,() -> InstagramGraph.singleAccount(multiple));
        assertThrows(InstagramGraph.AccountSelectionRequired.class,() -> InstagramGraph.singleAccount(paged));
        var wrongTarget = m.readTree("""
                {"granular_scopes":[{"scope":"instagram_content_publish","target_ids":["456"]}]}
                """);
        assertThrows(IllegalStateException.class,() -> InstagramGraph.verifyTarget(wrongTarget,"123"));
    }

    @Test void unifiedCredentialsCannotBeDecryptedUsingLegacyPurpose() {
        InstagramSettings s = config();
        s.loginConfigId = "987";
        UUID ws=UUID.randomUUID(), account=UUID.randomUUID();
        DriveTokenCipher cipher=new DriveTokenCipher(s.tokenKey);
        String sealed = cipher.seal("test-token",ws,account,s.credentialPurpose());
        assertThrows(IllegalStateException.class,() -> cipher.open(sealed,ws,account,"instagram-pilot"));
        s.loginConfigId="999";
        assertThrows(IllegalStateException.class,() -> cipher.open(sealed,ws,account,s.credentialPurpose()));
    }
}
