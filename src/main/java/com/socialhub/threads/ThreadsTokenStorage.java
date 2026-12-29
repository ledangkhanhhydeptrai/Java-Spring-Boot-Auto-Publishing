package com.socialhub.threads;

import com.socialhub.socialaccount.entity.SocialAccount;
import com.socialhub.socialaccount.repository.SocialAccountRepository;
import com.socialhub.workspace.repository.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;

@Service
public class ThreadsTokenStorage {
    private final SocialAccountRepository accounts;
    private final WorkspaceRepository workspaces;
    private final ThreadsPrivacyService privacy;
    private final ThreadsAppRegistry apps;
    public ThreadsTokenStorage(SocialAccountRepository accounts, WorkspaceRepository workspaces,
                               ThreadsPrivacyService privacy, ThreadsAppRegistry apps) {
        this.accounts=accounts; this.workspaces=workspaces; this.privacy=privacy; this.apps=apps;
    }
    @Value("${app.threads.token-key:}") private String tokenKey;
    @Transactional(rollbackFor = Exception.class)
    public boolean save(UUID workspaceId, String appId, String externalId, String name,
                        String token, long expiresIn, long flowIssuedAt) throws Exception {
        if (!apps.mayUse(appId)) return false;
        // Serialize ordinary connects. A new grant never transfers an existing
        // cross-app identity or adopts an orphaned brand assignment.
        var workspace = workspaces.findForThreadsOAuth(workspaceId).orElseThrow();
        var issuers = accounts.findThreadsIssuers(workspaceId);
        if (!apps.workspaceAllowsNewGrantIssuers(workspaceId, issuers, appId)) return false;
        boolean mixedIssuerOnboarding = !apps.workspaceAllowsIssuers(issuers, appId);
        String issuingApp = privacy.beforeGrant(appId, externalId, flowIssuedAt);
        if (!appId.equals(issuingApp)) return false;
        var existing = accounts.findThreadsForGrant(workspaceId, externalId);
        SocialAccount account;
        if (existing.isPresent()) {
            account = existing.get();
            if (!validTarget(account, appId, externalId, flowIssuedAt)) return false;
        } else {
            // The DB and brand mapping use a workspace-scoped raw external ID.
            // Do not inherit a prior assignment just because its account is absent.
            if (mixedIssuerOnboarding && accounts.hasThreadsBrandAssignment(workspaceId, externalId)) return false;
            account = new SocialAccount();
            account.workspace = workspace;
            account.platform = "THREADS";
            account.externalAccountId = externalId;
        }
        update(account, issuingApp, name, token, expiresIn, flowIssuedAt);
        return true;
    }
    /** Never create a row or change the issuer during reauthorization. */
    @Transactional(rollbackFor = Exception.class)
    public boolean reconnect(UUID workspaceId, UUID accountId, String appId, String externalId,
                             String name, String token, long expiresIn, long flowIssuedAt, String expectedFingerprint) throws Exception {
        if (!apps.mayUse(appId)) return false;
        String issuingApp = privacy.beforeGrant(appId, externalId, flowIssuedAt);
        SocialAccount account = accounts.findThreadsForReconnect(workspaceId, accountId).orElse(null);
        if (!appId.equals(issuingApp) || !validTarget(account, appId, externalId, flowIssuedAt)
                || !ThreadsReconnectIdentity.matches(account, expectedFingerprint)) return false;
        update(account, issuingApp, name, token, expiresIn, flowIssuedAt);
        return true;
    }

    private boolean validTarget(SocialAccount account, String appId, String externalId, long issued) {
        return account != null && "THREADS".equals(account.platform)
                && externalId.equals(account.externalAccountId) && apps.matches(account, appId)
                && (account.threadsOauthGrantStartedAt == null
                    || !account.threadsOauthGrantStartedAt.toInstant().isAfter(Instant.ofEpochSecond(issued)));
    }

    private void update(SocialAccount account, String issuingApp, String name, String token,
                        long expiresIn, long flowIssuedAt) throws Exception {
        if (expiresIn <= 0) throw new IllegalArgumentException("Expired Threads grant");
        String encrypted = encrypt(token);
        account.displayName = name;
        account.status = "CONNECTED";
        account.threadsOauthAppId = issuingApp;
        account.threadsOauthGrantStartedAt = Instant.ofEpochSecond(flowIssuedAt).atOffset(ZoneOffset.UTC);
        account.accessTokenEncrypted = encrypted;
        account.lastConnectedAt = OffsetDateTime.now(ZoneOffset.UTC);
        account.tokenExpiresAt = account.lastConnectedAt.plusSeconds(expiresIn);
        accounts.save(account);
    }

    private String encrypt(String plaintext) throws Exception {
        byte[] key = Base64.getDecoder().decode(tokenKey);
        if (key.length != 32) throw new IllegalArgumentException("THREADS_TOKEN_ENCRYPTION_KEY must be a Base64 encoded 32-byte key");
        byte[] iv = new byte[12]; new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] packed = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, packed, 0, iv.length);
        System.arraycopy(encrypted, 0, packed, iv.length, encrypted.length);
        return "aesgcm:v1:" + Base64.getEncoder().encodeToString(packed);
    }
}
