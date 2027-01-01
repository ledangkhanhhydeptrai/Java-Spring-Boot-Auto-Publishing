package com.socialhub.googlesheets.service;

import com.socialhub.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Local admission for READS only, in GoogleSheetsPreviewService.
 * Dedicated identities share a bucket per Workspace; all legacy ADC requests share one bucket.
 * The global bucket is deliberately conservative across projects and leaves headroom for other clients.
 * No sleeps, no blind retry, no writes, no credentials or provider response bodies in logs.
 */
@Component
public final class GoogleSheetsReadGuard {
    private static final Logger LOG = LoggerFactory.getLogger(GoogleSheetsReadGuard.class);
    private static final long WINDOW = 60_000;
    private static final long IDLE_RETENTION = 600_000;
    private static final int MAX_IDENTITIES = 4096;
    private final Map<String, Bucket> identities = new HashMap<>();
    private final ArrayDeque<Long> global = new ArrayDeque<>();
    private final int identityLimit;
    private final int globalLimit;
    private final LongSupplier time;
    private long globalBlockedUntil;
    private int globalStrikes;

    private static final class Bucket {
        final ArrayDeque<Long> stamps = new ArrayDeque<>();
        long blockedUntil;
        long lastSeen;
        int strikes;
        int serviceStrikes;
        long lastLogged;
        Bucket(long now) {
            blockedUntil = now;
            lastSeen = now;
            lastLogged = now - WINDOW;
        }
    }

    @Autowired
    public GoogleSheetsReadGuard(
            @Value("${app.google-sheets.read-guard.identity-per-minute:40}") int identityLimit,
            @Value("${app.google-sheets.read-guard.global-per-minute:200}") int globalLimit) {
        this(identityLimit, globalLimit, () -> System.nanoTime() / 1_000_000);
    }

    GoogleSheetsReadGuard(int identityLimit, int globalLimit, LongSupplier time) {
        if (identityLimit < 1 || globalLimit < identityLimit || globalLimit > 300 || identityLimit > 60)
            throw new IllegalArgumentException("Invalid Sheets read guard budgets");
        this.identityLimit = identityLimit;
        this.globalLimit = globalLimit;
        this.time = Objects.requireNonNull(time);
        globalBlockedUntil = time.getAsLong();
    }

    public record Scope(UUID workspace, boolean dedicated) {
        public Scope { Objects.requireNonNull(workspace); }
        String key() { return dedicated ? "workspace:" + workspace : "ADC"; }
    }

    /** Typed retry deadline, never includes provider bodies or credentials. */
    public static final class ReadWait extends ApiException {
        private final Scope scope;
        private final int retryAfterSeconds;
        public ReadWait(Scope scope, long retryAfterSeconds) {
            super(HttpStatus.SERVICE_UNAVAILABLE, "Google Sheets đang chờ hạn mức hoặc dịch vụ; thử lại sau "
                    + Math.max(1, Math.min(86400, retryAfterSeconds)) + " giây.");
            this.scope=Objects.requireNonNull(scope);
            this.retryAfterSeconds=(int)Math.max(1, Math.min(86400, retryAfterSeconds));
        }
        public Scope scope() { return scope; }
        public int retryAfterSeconds() { return retryAfterSeconds; }
    }

    public enum Quota { USER, PROJECT, UNKNOWN }
    public enum Operation { METADATA, VALUES, ACCOUNT_SETTINGS, APPROVAL_COLUMN }

    /** Cheap pre-check before token acquisition; not a reservation. */
    public void check(Scope scope, Operation operation) { permit(scope, operation, false); }

    /** Count immediately before the physical request, not before token refresh. */
    public void admit(Scope scope, Operation operation) { permit(scope, operation, true); }

    private synchronized void permit(Scope scope, Operation operation, boolean consume) {
        long now = time.getAsLong();
        expire(global, now);
        identities.values().removeIf(b -> now - b.lastSeen >= IDLE_RETENTION && b.blockedUntil <= now);
        Bucket b = identities.get(scope.key());
        if (b == null) {
            if (identities.size() >= MAX_IDENTITIES)
                throw new ReadWait(scope,60);
            b = new Bucket(now);
            identities.put(scope.key(), b);
        }
        b.lastSeen = now;
        expire(b.stamps, now);
        long wait = Math.max(globalBlockedUntil - now, b.blockedUntil - now);
        if (global.size() >= globalLimit) wait = Math.max(wait, WINDOW - (now - global.getFirst()));
        if (b.stamps.size() >= identityLimit) wait = Math.max(wait, WINDOW - (now - b.stamps.getFirst()));
        if (wait > 0) {
            if (now - b.lastLogged >= 10_000) {
                b.lastLogged = now;
                LOG.warn("[SHEETS-READ-GUARD] local_wait workspace={} dedicated={} operation={} retry_after_seconds={}",
                        scope.workspace(), scope.dedicated(), operation, seconds(wait));
            }
            throw new ReadWait(scope,seconds(wait));
        }
        if (consume) {
            b.stamps.addLast(now);
            global.addLast(now);
        }
    }

    public synchronized void observe(Scope scope, Operation operation, int status, Quota quota, long retryAfterMs) {
        long now = time.getAsLong();
        Bucket b = identities.get(scope.key());
        if (b == null) return;
        b.lastSeen = now;
        if (status == 429) {
            // Only explicitly identified project quota blocks all preview readers.
            // Unknown/user limit blocks the actual identity, not unrelated Workspaces.
            if (quota == Quota.PROJECT) {
                if (globalBlockedUntil <= now) globalStrikes = Math.min(4, globalStrikes + 1);
                globalBlockedUntil = Math.max(globalBlockedUntil, now + delay(globalStrikes, retryAfterMs));
            } else {
                if (b.blockedUntil <= now) b.strikes = Math.min(4, b.strikes + 1);
                b.blockedUntil = Math.max(b.blockedUntil, now + delay(b.strikes, retryAfterMs));
            }
            long wait = Math.max(globalBlockedUntil - now, b.blockedUntil - now);
            LOG.warn("[SHEETS-READ-GUARD] upstream_http=429 workspace={} dedicated={} operation={} quota={} retry_after_seconds={}",
                    scope.workspace(), scope.dedicated(), operation, quota, seconds(wait));
        } else if (status >= 500) {
            // 503 is scoped to the reader; it is not evidence of a project-wide quota.
            if(status==503) {
                if(b.blockedUntil<=now) b.serviceStrikes=Math.min(4,b.serviceStrikes+1);
                long serviceDelay=30_000L << Math.max(0,b.serviceStrikes-1);
                b.blockedUntil=Math.max(b.blockedUntil,now+
                        Math.max(serviceDelay,Math.min(86_400_000L,Math.max(0,retryAfterMs))));
                LOG.warn("[SHEETS-READ-GUARD] upstream_http=503 workspace={} dedicated={} operation={} retry_after_seconds={}",
                        scope.workspace(),scope.dedicated(),operation,seconds(b.blockedUntil-now));
                return;
            }
            LOG.warn("[SHEETS-READ-GUARD] upstream_http={} workspace={} dedicated={} operation={}",
                    status, scope.workspace(), scope.dedicated(), operation);
        } else if (status == 200) {
            // An earlier in-flight success cannot clear an active cooldown.
            if (b.blockedUntil <= now) { b.strikes = 0; b.serviceStrikes = 0; }
            if (globalBlockedUntil <= now) globalStrikes = 0;
        }
    }

    private static long delay(int strikes, long retryAfterMs) {
        long base = Math.min(300_000L, WINDOW << Math.max(0, strikes - 1));
        return Math.max(base, Math.min(86_400_000L, Math.max(0, retryAfterMs)));
    }
    private static long seconds(long millis) { return Math.max(1, (millis + 999) / 1000); }
    private static void expire(ArrayDeque<Long> stamps, long now) {
        while (!stamps.isEmpty() && now - stamps.getFirst() >= WINDOW) stamps.removeFirst();
    }

    public static long retryAfterMillis(String value, Instant wallTime) {
        if (value == null || value.isBlank()) return 0;
        try {
            if (value.matches("[0-9]{1,10}")) return Math.min(86_400L, Long.parseLong(value)) * 1000;
            return Math.max(0, Math.min(86_400_000L,
                    Duration.between(wallTime, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis()));
        } catch (RuntimeException ignored) { return 0; }
    }

    /** Called only after observe() for a real upstream 429/503. */
    public void deferUpstream(Scope scope, Operation operation, int status) {
        if(status!=429 && status!=503) return;
        check(scope,operation); // throws the actual remaining local/provider delay
        // Even if the bucket was evicted or a concurrent clock advance occurred.
        throw new ReadWait(scope,status==429?60:30);
    }
}
