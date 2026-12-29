package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.*;
import java.net.http.HttpClient;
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
            }
        } catch (Exception e) {
            clients.clear();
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

    public record Probe(boolean reachable, Integer httpStatus, String state) {
    }

    public Probe probe(String key) {
        if (!known(key)) return new Probe(false, null, "ROUTE_UNAVAILABLE");
        try {
            var request = HttpRequest.newBuilder(URI.create("https://graph.threads.net/"))
                    .timeout(Duration.ofSeconds(12)).GET().build();
            int status = clients.get(key).send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            boolean reachable = status >= 200 && status < 500 && status != 407 && status != 429;
            return new Probe(reachable, status, reachable ? "HTTP_REACHED" : "HTTP_UNAVAILABLE");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Probe(false, null, "INTERRUPTED");
        } catch (Exception e) {
            Throwable cause = e.getCause();
            Throwable detail = cause == null ? e : cause;

            log.warn(
                    "Threads egress probe failed | route={}, exception={}, cause={}, frames={}",
                    key,
                    e.getClass().getSimpleName(),
                    detail.getClass().getSimpleName(),
                    Arrays.toString(
                            Arrays.stream(detail.getStackTrace())
                                    .limit(8)
                                    .toArray(StackTraceElement[]::new)
                    )
            );

            return new Probe(false, null, "CONNECTION_FAILED");
        }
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
