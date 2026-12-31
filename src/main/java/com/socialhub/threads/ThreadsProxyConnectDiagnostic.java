package com.socialhub.threads;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Read-only diagnostic of the already configured HTTP proxy. Never used to send
 * provider requests, acquire grant evidence, assign accounts or publish.
 */
final class ThreadsProxyConnectDiagnostic {
    private static final String TARGET = "graph.threads.com:443";
    private static final int BUDGET_MS = 5000;
    private static final int MAX_HEADER = 8192;
    private static final int MAX_AUTH_BYTES = 4096;
    private static final Pattern STATUS = Pattern.compile("HTTP/1\\.[01] ([1-5][0-9]{2})(?: [\\x20-\\x7e]*)?");
    // A timed-out native DNS lookup may outlive its waiter. Bound worker count
    // and refuse work without queuing even in that case.
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            2, 2, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread t = new Thread(task, "threads-proxy-connect-diagnostic");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());
    static { WORKERS.allowCoreThreadTimeOut(true); }

    private ThreadsProxyConnectDiagnostic() {}

    // Deliberately not a record: generated toString must never expose credentials.
    static final class Route {
        private final String host;
        private final int port;
        private final String username;
        private final String password;

        Route(String host, int port, String username, String password) {
            this.host = host;
            this.port = port;
            this.username = username;
            this.password = password;
        }
    }

    record Result(String state, Integer httpStatus) {}

    static Result inspect(Route route) {
        if (route == null) return new Result("DIAGNOSTIC_UNAVAILABLE", null);
        // NO_PROXY means the TCP socket connects to the configured proxy itself,
        // without an implicit JVM SOCKS proxy. It never connects to Meta directly.
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            Future<Result> future;
            try {
                future = WORKERS.submit(() -> connect(socket, route));
            } catch (RejectedExecutionException e) {
                return new Result("DIAGNOSTIC_BUSY", null);
            }
            try {
                return future.get(BUDGET_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                return new Result("REQUEST_TIMEOUT", null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result("INTERRUPTED", null);
            } catch (ExecutionException e) {
                return new Result("CONNECTION_FAILED", null);
            } finally {
                // Closing the outer socket also unblocks any pending I/O.
                future.cancel(true);
            }
        } catch (IOException | RuntimeException e) {
            return new Result("CONNECTION_FAILED", null);
        }
    }

    private static Result connect(Socket socket, Route route) {
        boolean connected = false;
        try {
            byte[] auth = (route.username + ":" + route.password).getBytes(StandardCharsets.UTF_8);
            if (auth.length > MAX_AUTH_BYTES || route.username.indexOf(':') >= 0)
                return new Result("DIAGNOSTIC_UNAVAILABLE", null);
            // DNS is for the configured proxy only; the proxy resolves TARGET.
            InetSocketAddress address = new InetSocketAddress(route.host, route.port);
            if (address.isUnresolved()) return new Result("DNS_FAILURE", null);
            socket.connect(address, BUDGET_MS);
            connected = true;
            socket.setSoTimeout(BUDGET_MS);
            String request = "CONNECT " + TARGET + " HTTP/1.1\r\nHost: " + TARGET + "\r\n";
            // Existing configured HTTP proxy Basic credentials only, no provider token.
            if (!route.username.isBlank())
                request += "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString(auth) + "\r\n";
            socket.getOutputStream().write((request + "\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            // Accept only a complete bounded HTTP/1.x header. No response body,
            // no redirection, no follow-up request, no TLS or provider traffic.
            var header = new ByteArrayOutputStream();
            int tail = 0;
            var in = socket.getInputStream();
            while (header.size() < MAX_HEADER) {
                int value = in.read();
                if (value < 0) break;
                header.write(value);
                tail = (tail << 8) | value;
                if (tail == 0x0d0a0d0a) {
                    String text = header.toString(StandardCharsets.ISO_8859_1);
                    var match = STATUS.matcher(text.substring(0, text.indexOf("\r\n")));
                    if (!match.matches()) return new Result("INVALID_RESPONSE", null);
                    int status = Integer.parseInt(match.group(1));
                    if (status == 407) return new Result("PROXY_AUTH_REQUIRED", status);
                    if (status == 200) return new Result("TUNNEL_REACHED", status);
                    return new Result("PROXY_CONNECT_REJECTED", status);
                }
            }
            return new Result("INVALID_RESPONSE", null);
        } catch (UnknownHostException e) {
            return new Result("DNS_FAILURE", null);
        } catch (SocketTimeoutException e) {
            return new Result(connected ? "REQUEST_TIMEOUT" : "CONNECT_TIMEOUT", null);
        } catch (ConnectException | NoRouteToHostException e) {
            return new Result("CONNECT_FAILED", null);
        } catch (IOException | RuntimeException e) {
            // Never log raw exceptions, addresses, headers or credentials.
            return new Result("CONNECTION_FAILED", null);
        }
    }
}
