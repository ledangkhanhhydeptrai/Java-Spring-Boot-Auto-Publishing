package com.socialhub.threads;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import com.socialhub.socialaccount.entity.SocialAccount;
import java.time.*;
import java.lang.reflect.Field;
public final class ThreadsProxyHealthSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if(!ok) throw new AssertionError("Proxy check " + (checks+1));
        checks++;
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String APP="123", OTHER="456";
    private static ThreadsAppAvailability.Sample sample(SocialAccount a) {
        return new ThreadsAppAvailability.Sample(a.id,a.threadsOauthAppId,a.externalAccountId,
                a.accessTokenEncrypted,a.tokenExpiresAt,a.threadsOauthGrantStartedAt);
    }
    private static SocialAccount account(String app) {
        var a=new SocialAccount();
        a.id=UUID.randomUUID(); a.platform="THREADS"; a.status="CONNECTED"; a.threadsOauthAppId=app;
        a.externalAccountId="100"; a.accessTokenEncrypted="fixture-ciphertext";
        a.threadsOauthGrantStartedAt=OffsetDateTime.parse("2026-01-01T00:00:00Z");
        a.tokenExpiresAt=OffsetDateTime.parse("2026-01-02T00:00:00Z");
        return a;
    }
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        checks=0;
        var routes=new ThreadsEgressRoutes(null,JSON,"");
        var field=ThreadsEgressRoutes.class.getDeclaredField("clients");
        field.setAccessible(true);
        var clients=(Map<String,HttpClient>)field.get(routes);
        var ok=new Fake(new Reply(401,"ignored"));
        var bad=new Fake(new HttpConnectTimeoutException("secret fixture"));
        clients.put("fixture-a",ok);
        clients.put("fixture-b",bad);
        check(routes.healthSnapshot().get("fixture-a").state().equals("UNKNOWN"));
        check(ok.calls==0 && bad.calls==0);
        check(routes.probe("unknown").state().equals("ROUTE_UNAVAILABLE"));
        var result=routes.probe("fixture-a");
        check(result.reachable() && result.httpStatus()==401 && result.checkedAt()!=null);
        check(ok.request.uri().equals(URI.create("https://graph.threads.com/")));
        check(ok.request.headers().map().isEmpty() && ok.request.uri().getRawQuery()==null);
        check(ok.request.method().equals("GET"));
        check(routes.probe("fixture-a").equals(result) && ok.calls==1);
        check(routes.probe("fixture-b").state().equals("CONNECT_TIMEOUT"));
        check(routes.healthSnapshot().get("fixture-a").reachable());
        check(routes.healthSnapshot().get("fixture-b").state().equals("CONNECT_TIMEOUT"));
        check(ok.calls==1 && bad.calls==1);
        // Simulate time passing without sleeping or making real requests.
        var cacheField=ThreadsEgressRoutes.class.getDeclaredField("health");
        cacheField.setAccessible(true);
        var cache=(Map<String,Object>)cacheField.get(routes);
        var ctor=cache.get("fixture-a").getClass().getDeclaredConstructor(ThreadsEgressRoutes.Probe.class,long.class);
        ctor.setAccessible(true);
        cache.put("fixture-a",ctor.newInstance(result,System.nanoTime()-java.util.concurrent.TimeUnit.MINUTES.toNanos(6)));
        check(routes.healthSnapshot().get("fixture-a").state().equals("STALE"));
        check(!routes.healthSnapshot().get("fixture-a").reachable() && ok.calls==1);
        var rate=new ThreadsEgressRoutes.Probe(false,429,"RATE_LIMITED",System.currentTimeMillis());
        cache.put("fixture-b",ctor.newInstance(rate,System.nanoTime()-java.util.concurrent.TimeUnit.MINUTES.toNanos(2)));
        check(routes.probe("fixture-b").state().equals("RATE_LIMITED") && bad.calls==1);
        var next=new Fake(new Reply(403,"ignored"));
        clients.put("fixture-a",next);
        check(routes.probe("fixture-a").reachable() && next.calls==1);
        check(ThreadsEgressRoutes.probeClient(new Fake(new Reply(407,""))).state().equals("PROXY_AUTH_REQUIRED"));
        var denied = ThreadsEgressRoutes.probeClient(new Fake(new IOException("outer",
                new IOException("Tunnel failed, got: 407"))));
        check(!denied.reachable() && denied.httpStatus()==407 && denied.state().equals("PROXY_AUTH_REQUIRED"));
        check(ThreadsEgressRoutes.probeClient(new Fake(new IOException("fixture contains 407"))).state().equals("CONNECTION_FAILED"));
        check(ThreadsEgressRoutes.probeClient(new Fake(new IOException("Tunnel failed, got: 502"))).state().equals("CONNECTION_FAILED"));
        var proxyDenied = ThreadsReplyGrant.verify(new Fake(new Reply(407,"{\"error\":{\"code\":190}}")),
            JSON,APP,"fixture-secret","100","fixture-token",false,false);
        check(proxyDenied.outcome()==ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE);
        check(proxyDenied.http()==407 && proxyDenied.code()==-1 && proxyDenied.subcode()==-1);
        check("PROXY_AUTH_REQUIRED".equals(proxyDenied.transportState()));
        check(ThreadsAppAvailability.classify(List.of(proxyDenied))==ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE);
        var proxyException = ThreadsReplyGrant.verify(new Fake(new IOException("Tunnel failed, got: 407")),
            JSON,APP,"fixture-secret","100","fixture-token",false,false);
        check(proxyException.equals(proxyDenied));
        check(ThreadsAppAvailability.classify(List.of(new ThreadsReplyGrant.Verification(
            ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE,407,-1,-1)))==ThreadsAppAvailability.State.CHECK_REQUIRED);
        check(ThreadsAppAvailability.classify(List.of(new ThreadsReplyGrant.Verification(
            ThreadsReplyGrant.Outcome.PROVIDER_REJECTED,400,190,-1)))==ThreadsAppAvailability.State.CHECK_REQUIRED);
        check(ThreadsEgressRoutes.probeClient(new Fake(new Reply(429,""))).state().equals("RATE_LIMITED"));
        check(!ThreadsEgressRoutes.probeClient(new Fake(new Reply(503,""))).reachable());
        check(ThreadsEgressRoutes.probeClient(new Fake(new Reply(408,""))).state().equals("REQUEST_TIMEOUT"));
        check(ThreadsEgressRoutes.probeClient(new Fake(new UnknownHostException("hidden"))).state().equals("DNS_FAILURE"));
        check(ThreadsEgressRoutes.probeClient(new Fake(new javax.net.ssl.SSLException("hidden"))).state().equals("TLS_FAILURE"));
        check(ThreadsEgressRoutes.probeClient(new Fake(new ConnectException("hidden"))).state().equals("CONNECT_FAILED"));
        try {
            check(ThreadsEgressRoutes.probeClient(new Fake(new InterruptedException())).state().equals("INTERRUPTED"));
            check(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        var transientResult=ThreadsReplyGrant.verify(new Fake(new HttpConnectTimeoutException("secret fixture")),
            JSON,APP,"fixture-secret","100","fixture-token",false,false);
        check(transientResult.outcome()==ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE);
        check(transientResult.transportState().equals("CONNECT_TIMEOUT"));
        check(ThreadsAppAvailability.classify(List.of(transientResult))==ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE);
        check(ThreadsAppAvailability.recheckDelay(ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE,300000)==120000);
        check(ThreadsAppAvailability.recheckDelay(ThreadsAppAvailability.State.TECHNICAL_UNAVAILABLE,60000)==60000);
        check(ThreadsAppAvailability.recheckDelay(ThreadsAppAvailability.State.HEALTHY,300000)==300000);
        check(ThreadsAppAvailability.recheckDelay(ThreadsAppAvailability.State.CHECK_REQUIRED,300000)==300000);

        var apps=new ThreadsAppRegistry(APP,"one",OTHER,"two",APP,OTHER);
        var availability=new ThreadsAppAvailability(apps,null,JSON,routes,
            Clock.fixed(Instant.parse("2026-01-01T01:00:00Z"),ZoneOffset.UTC));
        Field enabled=ThreadsAppAvailability.class.getDeclaredField("enabled");
        enabled.setAccessible(true); enabled.setBoolean(availability,true);
        var a=account(APP); var held=account(APP); var quarantined=account(OTHER);
        var verified=new ThreadsReplyGrant.Verification(ThreadsReplyGrant.Outcome.VERIFIED,200,-1,-1);
        availability.observe(APP,ThreadsAppAvailability.State.HEALTHY);
        availability.recordProbe(APP,sample(a),proxyDenied);
        check(!availability.allows(a));
        check(!availability.claimGate().admissions().containsKey(a.id));
        check(routes.probe("fixture-a").reachable() && !availability.allows(a));
        availability.recordProbe(APP,sample(a),verified);
        check(availability.allows(a));
        check(availability.claimGate().matches(a));
        check(!availability.claimGate().matches(held));
        a.accessTokenEncrypted="changed";
        check(!availability.allows(a));
        check(!availability.claimGate().matches(a));
        availability.recordProbe(APP,sample(held),new ThreadsReplyGrant.Verification(
            ThreadsReplyGrant.Outcome.PROVIDER_REJECTED,400,190,-1));
        availability.recordProbe(APP,sample(held),verified);
        check(!availability.allows(held)); // sticky auth/policy hold
        availability.recordProbe(OTHER,sample(quarantined),verified);
        check(!availability.allows(quarantined));
        availability.recordProbe(APP,sample(a),new ThreadsReplyGrant.Verification(
            ThreadsReplyGrant.Outcome.RATE_LIMITED,429,-1,-1));
        availability.recordProbe(APP,sample(a),verified);
        check(!availability.allows(a) && availability.claimGate().admissions().isEmpty());
        check(availability.status(APP).state()==ThreadsAppAvailability.State.RATE_LIMITED);
        System.out.println("THREADS PROXY HEALTH SMOKE PASS: "+checks);
    }

    private record Reply(int statusCode, String body) {}

    private static final class Fake extends HttpClient {
        private final Queue<Object> replies;
        int calls;
        HttpRequest request;
        Fake(Object... replies) { this.replies = new ArrayDeque<>(List.of(replies)); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public SSLParameters sslParameters() { throw new UnsupportedOperationException(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            calls++;
            request = req;
            Object next = replies.remove();
            if (next instanceof IOException e) throw e;
            if (next instanceof InterruptedException e) throw e;
            Reply reply = (Reply) next;
            // Fixture response; route checks only inspect status.
            return new HttpResponse<>() {
                public int statusCode() { return reply.statusCode(); }
                public HttpRequest request() { return req; }
                public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
                public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (k,v)->true); }
                @SuppressWarnings("unchecked") public T body() { return (T) reply.body(); }
                public Optional<SSLSession> sslSession() { return Optional.empty(); }
                public URI uri() { return req.uri(); }
                public Version version() { return Version.HTTP_1_1; }
            };
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req,HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest req,HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> push) { throw new UnsupportedOperationException(); }
    }
}
