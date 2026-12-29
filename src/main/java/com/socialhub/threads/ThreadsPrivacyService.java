package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class ThreadsPrivacyService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ThreadsAppRegistry apps;
    private final String redirect;
    private final boolean enabled;

    public ThreadsPrivacyService(JdbcTemplate db, ObjectMapper json,
            ThreadsAppRegistry apps,
            @Value("${app.threads.redirect-uri:}") String redirect,
            @Value("${app.threads.privacy-callbacks-enabled:false}") boolean enabled) {
        this.db = db; this.json = json; this.apps = apps;
        this.redirect = redirect; this.enabled = enabled;
    }

    enum Kind { DEAUTHORIZE, DATA_DELETION }
    record Receipt(UUID code, String url) {}
    private record Existing(UUID code) {}

    @Transactional
    public Receipt receive(Kind kind, String signed) {
        requireEnabled();
        URI base = publicBase();
        // Match a callback to exactly one configured issuer using its HMAC.
        // Never select an issuer using the unverified payload's app_id.
        ThreadsPrivacySignature.Verified event = null;
        String appId = null;
        Instant now = Instant.now();
        for (var app : apps.configured()) {
            ThreadsPrivacySignature.Verified candidate;
            try { candidate = ThreadsPrivacySignature.verify(json, signed, app.id(), app.secret(), now); }
            catch (IllegalArgumentException e) { continue; }
            if (event != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ambiguous signed request");
            event = candidate;
            appId = app.id();
        }
        if (event == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid signed request");
        lock(appId, event.userId());
        var previous = db.query("""
            SELECT confirmation_code FROM threads_privacy_requests
             WHERE app_id=? AND event_kind=? AND fingerprint=?
            """, (rs,n) -> new Existing(rs.getObject(1, UUID.class)), appId, kind.name(), event.fingerprint());
        if (!previous.isEmpty()) return receipt(base, previous.getFirst().code());
        OffsetDateTime issued = event.issuedAt().atOffset(ZoneOffset.UTC);
        // Clear only a proven grant from this app and subject. Never infer the provenance of legacy rows.
        // A delayed deauthorization must not erase a grant created after that event.
        int disconnected = db.update("""
            UPDATE social_accounts
               SET status='DISCONNECTED', access_token_encrypted=NULL, token_expires_at=NULL
             WHERE platform='THREADS' AND threads_oauth_app_id=? AND external_account_id=?
               AND (status='CONNECTED' OR access_token_encrypted IS NOT NULL)
               AND (?='DATA_DELETION' OR threads_oauth_grant_started_at<=?)
            """, appId, event.userId(), kind.name(), issued);
        Boolean unknown = db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM social_accounts WHERE platform='THREADS'
              AND threads_oauth_app_id IS NULL AND external_account_id=?)
            """, Boolean.class, event.userId());
        // Deletion always requires review across stored content, media, receipts and backups.
        // No completion stubs or destructive cascade. Unknown provenance also requires review.
        String outcome = kind == Kind.DATA_DELETION || Boolean.TRUE.equals(unknown) || disconnected == 0
                ? "REVIEW_REQUIRED" : "TOKEN_REVOKED";
        UUID code = UUID.randomUUID();
        db.update("""
            INSERT INTO threads_privacy_requests(confirmation_code,app_id,external_user_id,event_kind,
                 fingerprint,issued_at,outcome,disconnected_count) VALUES (?,?,?,?,?,?,?,?)
            """, code, appId, event.userId(), kind.name(), event.fingerprint(), issued, outcome, disconnected);
        return receipt(base, code);
    }

    /** Called from the token storage transaction. Serialize grants with privacy callbacks. */
    @Transactional(propagation=Propagation.MANDATORY)
    public String beforeGrant(String appId, String user, long flowIssuedAt) {
        if (apps.byId(appId).isEmpty() || !user.matches("[0-9]{1,255}"))
            throw new IllegalStateException("Invalid OAuth grant identity");
        lock(appId, user);
        // Preserve the deletion tombstone even after an operator completes review.
        // A future fresh-consent policy must be approved separately; never reopen automatically.
        Boolean blocked = db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM threads_privacy_requests
              WHERE app_id=? AND external_user_id=?
                AND (event_kind='DATA_DELETION' OR
                     (event_kind='DEAUTHORIZE' AND issued_at>=?)))
            """, Boolean.class, appId, user, Instant.ofEpochSecond(flowIssuedAt).atOffset(ZoneOffset.UTC));
        if (!Boolean.FALSE.equals(blocked)) throw new IllegalStateException("Privacy request requires review or a fresh authorization");
        return appId;
    }

    @Transactional(readOnly=true)
    public String deletionStatus(UUID code) {
        var rows = db.queryForList("""
            SELECT outcome FROM threads_privacy_requests
             WHERE confirmation_code=? AND event_kind='DATA_DELETION'
            """, String.class, code);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Request not found");
        return switch (rows.getFirst()) {
            case "REVIEW_REQUIRED" -> "PENDING_MANUAL_REVIEW";
            case "PROCESSING" -> "PROCESSING";
            case "COMPLETED" -> "COMPLETED";
            default -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Deletion status unavailable");
        };
    }

    private void lock(String appId, String user) {
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", (rs,n) -> 1, "threads-privacy:"+appId+":"+user);
    }

    private void requireEnabled() {
        if (!enabled || apps.configured().isEmpty())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Privacy callback unavailable");
    }

    private URI publicBase() {
        try {
            URI uri = URI.create(redirect);
            if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || uri.getQuery()!=null || uri.getFragment()!=null
                    || !"/api/threads/oauth/callback".equals(uri.getPath()))
                throw new IllegalArgumentException();
            return uri;
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Privacy callback unavailable");
        }
    }

    private static Receipt receipt(URI base, UUID code) {
        return new Receipt(code,base.resolve("/api/threads/oauth/data-deletion/status/"+code).toString());
    }
}
