package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import javax.net.ssl.SSLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Static company-operated HTTP CONNECT routes. Never rotates or falls back for a bound account.
 */
@Service
public class ThreadsEgressRoutes {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]{1,253}");
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ThreadsEgressRoutes.class);
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String configFile;
    private final ThreadsAppRegistry apps;
    private final HttpClient direct = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, HttpClient> clients = new LinkedHashMap<>();
    private final Map<String, ThreadsProxyConnectDiagnostic.Route> diagnosticRoutes = new LinkedHashMap<>();
    private boolean configValid = true;
    @Value("${app.meta.egress.max-accounts-per-route:5}")
    private int capacity = 5;

    public int capacity() {
        return capacity;
    }

    public boolean hasCapacity(long assigned) {
        return capacity > 0 && assigned < capacity;
    }

    public ThreadsEgressRoutes(JdbcTemplate db, ObjectMapper json, String configFile) {
        this(db, json, configFile, new ThreadsAppRegistry("", "", "", "", ""));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ThreadsEgressRoutes(JdbcTemplate db, ObjectMapper json,
                               @Value("${app.threads.egress.config-file:}") String configFile,
                               ThreadsAppRegistry apps) {
        this.db = db;
        this.json = json;
        this.configFile = configFile;
        this.apps = apps;
    }

    @PostConstruct
    void load() {
        if (configFile == null || configFile.isBlank()) return;
        try {
            Path path = Path.of(configFile);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 65536)
                throw new IllegalArgumentException("Invalid egress file");
            var nodes = json.readTree(Files.readAllBytes(path));
            if (!nodes.isArray() || nodes.size() > 100) throw new IllegalArgumentException("Invalid route list");
            Set<String> endpoints = new HashSet<>();
            for (var node : nodes) {
                String key = node.path("key").asText("");
                String host = node.path("host").asText("");
                int port = node.path("port").asInt(-1);
                String username = node.path("username").asText("");
                String password = node.path("password").asText("");
                if (!KEY.matcher(key).matches() || !HOST.matcher(host).matches() || port < 1 || port > 65535
                        || clients.containsKey(key) || username.isBlank() != password.isBlank()
                        || !endpoints.add(host.toLowerCase(Locale.ROOT) + ":" + port))
                    throw new IllegalArgumentException("Invalid route");
                var builder = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .proxy(ProxySelector.of(
                                InetSocketAddress.createUnresolved(host, port)));
                if (!username.isBlank()) {
                    builder.authenticator(new Authenticator() {
                        @Override
                        protected PasswordAuthentication getPasswordAuthentication() {
                            if (getRequestorType() != RequestorType.PROXY || getRequestingPort() != port
                                    || !host.equalsIgnoreCase(getRequestingHost())) return null;
                            return new PasswordAuthentication(username, password.toCharArray());
                        }
                    });
                }
                clients.put(key, builder.build());
                diagnosticRoutes.put(key, new ThreadsProxyConnectDiagnostic.Route(host, port, username, password));
            }
        } catch (Exception e) {
            clients.clear();
            diagnosticRoutes.clear();
            configValid = false;
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Threads egress configuration invalid; assigned routes unavailable");
        }
    }

    public boolean configured() {
        return configValid;
    }

    public List<String> keys() {
        return List.copyOf(clients.keySet());
    }

    public boolean known(String key) {
        return configValid && key != null && clients.containsKey(key);
    }

    public HttpClient forAccount(UUID account) {
        // This catches account-bound quota, receipt, recovery and publish reads
        // even when the optional app-health admission worker is disabled.
        if (!apps.quarantinedIds().isEmpty()) {
            var issuers = db.query("SELECT threads_oauth_app_id FROM social_accounts WHERE id=? AND platform='THREADS'",
                    (r, n) -> r.getString(1), account);
            if (issuers.size() != 1 || apps.isQuarantined(issuers.getFirst()))
                throw new IllegalStateException("Threads account app unavailable");
        }
        var keys = db.query("SELECT proxy_key FROM threads_egress_bindings WHERE account_id=?", (r, n) -> r.getString(1), account);
        if (keys.isEmpty()) return direct;
        if (keys.size() != 1 || !known(keys.getFirst()))
            throw new IllegalStateException("Assigned Threads egress unavailable");
        return clients.get(keys.getFirst());
    }

    // Diagnostics only. Never consulted by publishing, routing or assignment admission.
    private static final URI PROBE_URI = URI.create("https://graph.threads.com/");
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(60);
    private static final long RATE_COOLDOWN = TimeUnit.MINUTES.toNanos(15);
    private static final long FRESHNESS = TimeUnit.MINUTES.toNanos(5);
    private final Map<String, CachedProbe> health = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> probeLocks = new ConcurrentHashMap<>();
    private final Semaphore probeSlots = new Semaphore(2);
    private record CachedProbe(Probe result, long completedNanos) {}
    public record Probe(boolean reachable, Integer httpStatus, String state, Long checkedAt) {
        public Probe(boolean reachable, Integer httpStatus, String state) {
            this(reachable,httpStatus,state,null);
        }
    }

    public Map<String,Probe> healthSnapshot() {
        Map<String,Probe> result = new LinkedHashMap<>();
        for (String key : keys()) {
            var cached = health.get(key);
            if (cached == null) result.put(key,new Probe(false,null,"UNKNOWN"));
            else if (System.nanoTime()-cached.completedNanos() >= FRESHNESS)
                result.put(key,new Probe(false,null,"STALE",cached.result().checkedAt()));
            else result.put(key,cached.result());
        }
        return Collections.unmodifiableMap(result);
    }

    public Probe probe(String key) {
        if (!known(key)) return new Probe(false,null,"ROUTE_UNAVAILABLE");
        var lock = probeLocks.computeIfAbsent(key,k->new ReentrantLock());
        if (!lock.tryLock()) return new Probe(false,null,"PROBE_BUSY");
        try {
            var cached = health.get(key);
            if (cached != null && System.nanoTime()-cached.completedNanos() <
                    ("RATE_LIMITED".equals(cached.result().state()) ? RATE_COOLDOWN : COOLDOWN))
                return cached.result();
            if (!probeSlots.tryAcquire()) return new Probe(false,null,"PROBE_BUSY");
            try {
                var result = probeClient(clients.get(key));
                // Only refine an ambiguous manual route probe. Never call from
                // forAccount(), grant verification, admission or publishing.
                if ("CONNECTION_FAILED".equals(result.state())) {
                    var diagnostic = ThreadsProxyConnectDiagnostic.inspect(diagnosticRoutes.get(key));
                    log.info("[THREADS PROXY CONNECT] route={} state={} http={}",key,
                            diagnostic.state(),diagnostic.httpStatus());
                    result = refineProbe(result, diagnostic);
                }
                if (!"INTERRUPTED".equals(result.state())) {
                    health.put(key,new CachedProbe(result,System.nanoTime()));
                    log.info("[THREADS PROXY HEALTH] route={} state={} http={}",key,result.state(),result.httpStatus());
                }
                return result;
            } finally { probeSlots.release(); }
        } finally { lock.unlock(); }
    }

    static Probe refineProbe(Probe original, ThreadsProxyConnectDiagnostic.Result diagnostic) {
        if (!"CONNECTION_FAILED".equals(original.state())) return original;
        // A successful CONNECT alone is NOT a verified HTTPS/provider response.
        // Refine only observed failures; do not mark a route or a grant healthy.
        if ("PROXY_AUTH_REQUIRED".equals(diagnostic.state()) && Integer.valueOf(407).equals(diagnostic.httpStatus()))
            return new Probe(false,407,"PROXY_AUTH_REQUIRED",System.currentTimeMillis());
        return switch(diagnostic.state()) {
            case "DNS_FAILURE", "CONNECT_FAILED", "CONNECT_TIMEOUT", "REQUEST_TIMEOUT" ->
                    new Probe(false,null,diagnostic.state(),System.currentTimeMillis());
            case "INTERRUPTED" -> new Probe(false,null,"INTERRUPTED");
            default -> original;
        };
    }

    static Probe probeClient(HttpClient client) {
        if (client.followRedirects()!=HttpClient.Redirect.NEVER)
            return new Probe(false,null,"ROUTE_UNAVAILABLE");
        try {
            // Same HTTPS origin as debug_token, without credentials or redirects.
            var request = HttpRequest.newBuilder(PROBE_URI).timeout(Duration.ofSeconds(12)).GET().build();
            int status = client.send(request,HttpResponse.BodyHandlers.discarding()).statusCode();
            String state = switch(status) {
                case 407 -> "PROXY_AUTH_REQUIRED";
                case 408 -> "REQUEST_TIMEOUT";
                case 429 -> "RATE_LIMITED";
                default -> status >= 200 && status < 500 ? "HTTP_REACHED" : "HTTP_UNAVAILABLE";
            };
            return new Probe("HTTP_REACHED".equals(state),status,state,System.currentTimeMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Probe(false,null,"INTERRUPTED");
        } catch (Exception e) {
            String state = transportFailure(e);
            return new Probe(false,"PROXY_AUTH_REQUIRED".equals(state) ? 407 : null,
                    state,System.currentTimeMillis());
        }
    }

    // Never return/log exception messages, URLs, proxy addresses or token-bearing requests.
    static String transportFailure(Throwable error) {
        Throwable e=error;
        for (int i=0;e!=null && i<12;i++,e=e.getCause()) {
            if (e instanceof HttpConnectTimeoutException) return "CONNECT_TIMEOUT";
            if (e instanceof HttpTimeoutException || e instanceof SocketTimeoutException) return "REQUEST_TIMEOUT";
            if (e instanceof UnknownHostException || e instanceof java.nio.channels.UnresolvedAddressException) return "DNS_FAILURE";
            if (e instanceof SSLException) return "TLS_FAILURE";
            if (e instanceof ConnectException || e instanceof NoRouteToHostException) return "CONNECT_FAILED";
            // HttpClient may surface a CONNECT denial as a plain IOException.
            // Recognize only its exact 407 form; do not log or return exception text.
            if (e.getClass() == java.io.IOException.class && "Tunnel failed, got: 407".equals(e.getMessage()))
                return "PROXY_AUTH_REQUIRED";
        }
        return "CONNECTION_FAILED";
    }

    /**
     * Serialize assignment and provider claim on the same persisted account.
     */
    void lockJobAccount(UUID job) {
        var ids = db.query("SELECT a.id FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id WHERE j.id=? FOR UPDATE OF a",
                (r, n) -> r.getObject(1, UUID.class), job);
        // Invalid/missing configured route must not consume a publishing attempt.
        if (ids.size() == 1) {
            try {
                forAccount(ids.getFirst());
            } catch (IllegalStateException e) {
                throw new com.socialhub.common.ApiException(org.springframework.http.HttpStatus.CONFLICT, "THREADS_EGRESS_UNAVAILABLE");
            }
        }
    }
}
