package com.socialhub.threads;

import com.socialhub.socialaccount.entity.SocialAccount;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Credentials are deployment configuration, never business/account identifiers.
 * Legacy rows have no proven issuer until a successful, identity-checked OAuth grant.
 * The explicit legacy app setting routes requests but does not backfill provenance.
 */
@Component
public final class ThreadsAppRegistry {
    static final class App {
        private final String id;
        private final String secret;
        private App(String id, String secret) {
            this.id = id;
            this.secret = secret;
        }
        String id() { return id; }
        String secret() { return secret; }
    }

    private final App primary;
    private final App secondary;
    private final String legacyAppId;
    private final List<App> configured;
    private final Set<String> quarantined;
    private final Set<UUID> approvedOnboardingWorkspaces;

    public ThreadsAppRegistry(String primaryId, String primarySecret, String secondaryId,
                              String secondarySecret, String legacyAppId) {
        this(primaryId, primarySecret, secondaryId, secondarySecret, legacyAppId, "");
    }

    public ThreadsAppRegistry(String primaryId, String primarySecret, String secondaryId,
                              String secondarySecret, String legacyAppId, String quarantinedAppIds) {
        this(primaryId, primarySecret, secondaryId, secondarySecret, legacyAppId, quarantinedAppIds, "");
    }

    @Autowired
    public ThreadsAppRegistry(
            @Value("${app.threads.app-id:}") String primaryId,
            @Value("${app.threads.app-secret:}") String primarySecret,
            @Value("${app.threads.secondary-app-id:}") String secondaryId,
            @Value("${app.threads.secondary-app-secret:}") String secondarySecret,
            @Value("${app.threads.legacy-app-id:}") String legacyAppId,
            @Value("${app.threads.quarantined-app-ids:}") String quarantinedAppIds,
            @Value("${app.threads.approved-primary-onboarding.workspace-ids:}") String approvedWorkspaceIds) {
        primary = validate(primaryId, primarySecret);
        secondary = validate(secondaryId, secondarySecret);
        this.legacyAppId = legacyAppId.trim();
        var apps = new ArrayList<App>();
        if (primary != null) apps.add(primary);
        if (secondary != null) {
            if (primary == null || secondary.id().equals(primary.id()) || secondary.secret().equals(primary.secret()))
                throw new IllegalArgumentException("Threads apps must have distinct IDs and secrets");
            apps.add(secondary);
        }
        configured = List.copyOf(apps);
        if (!this.legacyAppId.isEmpty() && byId(this.legacyAppId).isEmpty())
            throw new IllegalArgumentException("Configured legacy Threads app is unavailable");
        var ids = new TreeSet<String>();
        if (!quarantinedAppIds.isBlank()) {
            for (String value : quarantinedAppIds.split(",", -1)) {
                String id = value.trim();
                if (byId(id).isEmpty() || !ids.add(id))
                    throw new IllegalArgumentException("Invalid Threads app quarantine configuration");
            }
        }
        quarantined = Set.copyOf(ids);
        var workspaces = new java.util.HashSet<UUID>();
        if (!approvedWorkspaceIds.isBlank()) {
            for (String value : approvedWorkspaceIds.split(",", -1)) {
                String id = value.trim();
                UUID uuid = UUID.fromString(id);
                if (!uuid.toString().equalsIgnoreCase(id) || !workspaces.add(uuid))
                    throw new IllegalArgumentException("Invalid approved Threads onboarding workspace");
            }
        }
        approvedOnboardingWorkspaces = Set.copyOf(workspaces);
    }

    private static App validate(String id, String secret) {
        if (id.isBlank() && secret.isBlank()) return null;
        if (!id.matches("[0-9]{1,64}") || secret.isBlank())
            throw new IllegalArgumentException("Incomplete or invalid Threads app configuration");
        return new App(id, secret);
    }

    @Value("${app.threads.primary-app-name:Primary}") private String primaryName = "Primary";
    @Value("${app.threads.secondary-app-name:Secondary}") private String secondaryName = "Secondary";

    String appName(String id) {
        if (primary != null && primary.id().equals(id)) return primaryName;
        if (secondary != null && secondary.id().equals(id)) return secondaryName;
        return null;
    }

    List<App> configured() { return configured; }
    String legacyId() { return legacyAppId; }
    Set<String> quarantinedIds() { return quarantined; }
    boolean isQuarantined(String issuer) {
        return quarantined.contains(issuer == null ? legacyAppId : issuer);
    }
    boolean mayUse(String appId) {
        return appId != null && byId(appId).isPresent() && !isQuarantined(appId);
    }
    Optional<App> byId(String id) {
        return configured.stream().filter(app -> app.id().equals(id)).findFirst();
    }
    Optional<App> forNewGrant(String key) {
        if (key == null || "primary".equals(key)) return Optional.ofNullable(primary);
        if ("secondary".equals(key)) return Optional.ofNullable(secondary);
        return Optional.empty();
    }
    Optional<App> forAccount(SocialAccount account) {
        if (account == null) return Optional.empty();
        return forIssuer(account.threadsOauthAppId);
    }
    Optional<App> forIssuer(String issuer) {
        return byId(issuer == null ? legacyAppId : issuer);
    }
    boolean matches(SocialAccount account, String appId) {
        return forAccount(account).map(app -> Objects.equals(app.id(), appId)).orElse(false);
    }
    // Phase 1 intentionally isolates app identities by workspace. There is no
    // provider-proven cross-app subject mapping; never import a competing identity
    // into a workspace that already uses a different (or unknown) issuer.
    boolean workspaceAllows(List<SocialAccount> rows, String appId) {
        return workspaceAllowsIssuers(rows.stream().map(row -> row.threadsOauthAppId).toList(), appId);
    }
    boolean workspaceAllowsIssuers(List<String> issuers, String appId) {
        return mayUse(appId) && issuers.stream()
                .allMatch(issuer -> forIssuer(issuer).map(app -> app.id().equals(appId)).orElse(false));
    }

    // Only new, independently authorized grants to the primary app may coexist
    // with explicitly quarantined issuers. This is not an identity migration.
    boolean workspaceAllowsNewGrant(UUID workspaceId, List<SocialAccount> rows, String appId) {
        return workspaceAllowsNewGrantIssuers(workspaceId,
                rows.stream().map(row -> row.threadsOauthAppId).toList(), appId);
    }

    boolean workspaceAllowsNewGrantIssuers(UUID workspaceId, List<String> issuers, String appId) {
        if (workspaceAllowsIssuers(issuers, appId)) return true;
        if (workspaceId == null || !approvedOnboardingWorkspaces.contains(workspaceId)
                || primary == null || !primary.id().equals(appId) || !mayUse(appId)) return false;
        return issuers.stream().allMatch(issuer -> forIssuer(issuer)
                .map(app -> isQuarantined(app.id()) || (issuer != null && app.id().equals(appId))).orElse(false));
    }
}
