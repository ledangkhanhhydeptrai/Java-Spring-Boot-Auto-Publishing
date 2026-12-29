
package com.socialhub.socialaccount.repository;

import com.socialhub.socialaccount.entity.SocialAccount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SocialAccountRepository
        extends JpaRepository<SocialAccount, UUID> {

    // PostgreSQL FOR UPDATE conflicts with the FK's FOR KEY SHARE lock on new jobs.
    // Keep this and the history check inside the same READ COMMITTED transaction.
    @Query(value = """
            SELECT a.* FROM social_accounts a
            WHERE a.id = :id AND a.workspace_id = :workspaceId
            FOR UPDATE
            """, nativeQuery = true)
    Optional<SocialAccount> findForDeletion(
            @Param("workspaceId") UUID workspaceId, @Param("id") UUID id);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM publishing_jobs j WHERE j.social_account_id = :id
            )
            """, nativeQuery = true)
    boolean hasPublishingJobs(@Param("id") UUID id);

    Optional<SocialAccount> findByIdAndWorkspaceIdAndPlatform(UUID id, UUID workspaceId, String platform);

    // Reauthorization may update only this existing Threads row in the authorized workspace.
    @Query(value = """
            SELECT a.* FROM social_accounts a
            WHERE a.id = :id AND a.workspace_id = :workspaceId AND a.platform = 'THREADS'
            FOR UPDATE
            """, nativeQuery = true)
    Optional<SocialAccount> findThreadsForReconnect(
            @Param("workspaceId") UUID workspaceId, @Param("id") UUID id);

    // Query issuers without loading mutable token entities into the persistence context.
    @Query("SELECT a.threadsOauthAppId FROM SocialAccount a WHERE a.workspace.id = :workspaceId AND a.platform = 'THREADS'")
    List<String> findThreadsIssuers(@Param("workspaceId") UUID workspaceId);

    @Query(value = """
            SELECT a.* FROM social_accounts a
            WHERE a.workspace_id = :workspaceId AND a.platform = 'THREADS'
              AND a.external_account_id = :externalId
            FOR UPDATE
            """, nativeQuery = true)
    Optional<SocialAccount> findThreadsForGrant(@Param("workspaceId") UUID workspaceId,
                                               @Param("externalId") String externalId);

    // Read-only collision guard for approved onboarding. A new issuer must
    // not implicitly inherit a historical external-ID-based brand assignment.
    @Query(value = """
            SELECT EXISTS (SELECT 1 FROM public.company_sheet_brand_accounts b
                WHERE b.workspace_id = :workspaceId AND b.external_account_id = :externalId)
            """, nativeQuery = true)
    boolean hasThreadsBrandAssignment(@Param("workspaceId") UUID workspaceId,
                                      @Param("externalId") String externalId);

    List<SocialAccount> findByWorkspaceId(UUID workspaceId);

    boolean existsByWorkspaceIdAndPlatformAndExternalAccountId(
            UUID workspaceId,
            String platform,
            String externalAccountId
    );

    Optional<SocialAccount> findByWorkspaceIdAndPlatformAndExternalAccountId(
            UUID workspaceId,
            String platform,
            String externalAccountId
    );

    List<SocialAccount> findByWorkspaceIdAndPlatform(
            UUID workspaceId,
            String platform
    );
}
