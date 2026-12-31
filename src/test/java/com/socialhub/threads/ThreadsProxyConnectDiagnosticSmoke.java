package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ThreadsProxyConnectDiagnosticSmoke {
    private static int checks;
    private static final String USER = "fixture-user", PASS = "fixture-password";
    private static final String AUTH = "Proxy-Authorization: Basic " + Base64.getEncoder()
            .encodeToString((USER + ":" + PASS).getBytes(StandardCharsets.UTF_8));
    private static final String DENIED = "HTTP/1.1 407 Proxy Authentication Required\r\n"
            + "Proxy-Authenticate: Basic realm=\"fixture\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("CONNECT diagnostic check " + (checks + 1));
        checks++;
    }

    // Real loopback TCP proxy; it NEVER forwards a CONNECT upstream.
    private static final class Fixture implements AutoCloseable {
        final ServerSocket server;
        final Thread worker;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicBoolean authSeen = new AtomicBoolean(), wrongTarget = new AtomicBoolean();
        final CountDownLatch received = new CountDownLatch(1);
        volatile Socket active;
        volatile boolean closed;
        Fixture(String reply, boolean stall) throws IOException {
            server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            worker = new Thread(() -> {
                while (!closed) {
                    try (Socket s = server.accept()) {
                        active = s;
                        s.setSoTimeout(3000);
                        var reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                        String line = reader.readLine();
                        if (!"CONNECT graph.threads.com:443 HTTP/1.1".equals(line)) wrongTarget.set(true);
                        for (int n = 0; n < 32; n++) {
                            line = reader.readLine();
                            if (line == null || line.isEmpty()) break;
                            if (AUTH.equals(line)) authSeen.set(true);
                        }
                        requests.incrementAndGet();
                        received.countDown();
                        if (stall) Thread.sleep(20_000);
                        else {
                            s.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
                            s.getOutputStream().flush();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (IOException e) {
                        if (closed) return;
                    } finally { active = null; }
                }
            }, "connect-loopback-fixture");
            worker.setDaemon(true);
            worker.start();
        }
        ThreadsProxyConnectDiagnostic.Route route() {
            return new ThreadsProxyConnectDiagnostic.Route("127.0.0.1", server.getLocalPort(), USER, PASS);
        }
        @Override public void close() throws Exception {
            closed = true;
            server.close();
            Socket s = active;
            if (s != null) s.close();
            worker.interrupt();
            worker.join(2000);
        }
    }

    public static void main(String[] args) throws Exception {
        checks = 0;
        var original = new ThreadsEgressRoutes.Probe(false,null,"CONNECTION_FAILED",1L);
        try (var proxy = new Fixture(DENIED,false)) {
            var result = ThreadsProxyConnectDiagnostic.inspect(proxy.route());
            check("PROXY_AUTH_REQUIRED".equals(result.state()));
            check(Integer.valueOf(407).equals(result.httpStatus()));
            check(proxy.requests.get()==1 && proxy.authSeen.get() && !proxy.wrongTarget.get());
            var refined = ThreadsEgressRoutes.refineProbe(original,result);
            check(!refined.reachable() && refined.httpStatus()==407 && "PROXY_AUTH_REQUIRED".equals(refined.state()));
            check(!proxy.route().toString().contains(PASS));
        }
        // Actual configured route using the actual HttpClient and actual 407 proxy.
        // JDKs may return 407 directly or throw after authentication retries.
        try (var proxy = new Fixture(DENIED,false)) {
            var file = Files.createTempFile("connect-fixture-", ".json");
            try {
                new ObjectMapper().writeValue(file.toFile(), java.util.List.of(java.util.Map.of(
                        "key","fixture-route","host","127.0.0.1","port",proxy.server.getLocalPort(),
                        "username",USER,"password",PASS)));
                var routes = new ThreadsEgressRoutes(null,new ObjectMapper(),file.toString());
                routes.load();
                check(routes.configured());
                var result = routes.probe("fixture-route");
                check(!result.reachable() && Integer.valueOf(407).equals(result.httpStatus())
                        && "PROXY_AUTH_REQUIRED".equals(result.state()));
                check(proxy.requests.get()>=1 && !proxy.wrongTarget.get());
                int count = proxy.requests.get();
                check(routes.probe("fixture-route").equals(result) && proxy.requests.get()==count);
                check(routes.healthSnapshot().get("fixture-route").equals(result));
                check("ROUTE_UNAVAILABLE".equals(routes.probe("not-configured").state()));
                System.out.println("REAL CONFIGURED ROUTE HTTP 407 PASS; CONNECT requests="+count);
            } finally { Files.deleteIfExists(file); }
        }
        try (var proxy = new Fixture("HTTP/1.1 200 Connection established\r\n\r\n",false)) {
            var result=ThreadsProxyConnectDiagnostic.inspect(proxy.route());
            check("TUNNEL_REACHED".equals(result.state()) && result.httpStatus()==200);
            check(ThreadsEgressRoutes.refineProbe(original,result).equals(original));
            check(proxy.requests.get()==1);
        }
        try (var proxy = new Fixture("HTTP/1.1 502 Bad Gateway\r\n\r\n",false)) {
            var result=ThreadsProxyConnectDiagnostic.inspect(proxy.route());
            check("PROXY_CONNECT_REJECTED".equals(result.state()) && result.httpStatus()==502);
            check(ThreadsEgressRoutes.refineProbe(original,result).equals(original));
        }
        for (String bad : new String[] {"HTTP/1.1 407 Proxy Authentication Required\r\n",
                "garbage 407\r\n\r\n",
                "HTTP/1.1 407 Proxy Authentication Required\r\nX-Large: "+"x".repeat(9000)+"\r\n\r\n"}) {
            try (var proxy = new Fixture(bad,false)) {
                var result=ThreadsProxyConnectDiagnostic.inspect(proxy.route());
                check("INVALID_RESPONSE".equals(result.state()) && result.httpStatus()==null);
            }
        }
        // Two bounded workers, no queue; wall deadline closes even a silent socket.
        try (var a = new Fixture("",true); var b = new Fixture("",true);
             var callers = Executors.newFixedThreadPool(2)) {
            long start = System.nanoTime();
            Future<ThreadsProxyConnectDiagnostic.Result> one=callers.submit(()->ThreadsProxyConnectDiagnostic.inspect(a.route()));
            Future<ThreadsProxyConnectDiagnostic.Result> two=callers.submit(()->ThreadsProxyConnectDiagnostic.inspect(b.route()));
            check(a.received.await(3,TimeUnit.SECONDS) && b.received.await(3,TimeUnit.SECONDS));
            check("DIAGNOSTIC_BUSY".equals(ThreadsProxyConnectDiagnostic.inspect(a.route()).state()));
            check("REQUEST_TIMEOUT".equals(one.get(7,TimeUnit.SECONDS).state()));
            check("REQUEST_TIMEOUT".equals(two.get(7,TimeUnit.SECONDS).state()));
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<8500);
        }
        check("DIAGNOSTIC_UNAVAILABLE".equals(ThreadsProxyConnectDiagnostic.inspect(null).state()));
        check(ThreadsEgressRoutes.refineProbe(original,new ThreadsProxyConnectDiagnostic.Result("PROXY_AUTH_REQUIRED",null)).equals(original));
        var success=new ThreadsEgressRoutes.Probe(true,400,"HTTP_REACHED",1L);
        check(ThreadsEgressRoutes.refineProbe(success,new ThreadsProxyConnectDiagnostic.Result("PROXY_AUTH_REQUIRED",407)).equals(success));
        System.out.println("THREADS PROXY CONNECT LIVE SOCKET SMOKE PASS: "+checks);
    }
}
