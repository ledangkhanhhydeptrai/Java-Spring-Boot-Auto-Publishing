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

public final class ThreadsReplyGrantSmoke {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String APP = "123";
    private static final String USER = "456";
    private static final String SECRET = "fake-app-secret";
    private static final String TOKEN = "fake-user-token";
    private static final String GOOD = """
        {"data":{"type":"USER","user_id":"456","is_valid":true,
        "scopes":["threads_basic","threads_content_publish","threads_manage_replies"]}}
        """;
    private static int checks;

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Check " + (checks + 1));
        checks++;
    }

    public static void main(String[] args) throws Exception {
        checks = 0;
        var O = ThreadsReplyGrant.Outcome.VERIFIED;
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD),APP,USER) == O);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("\"type\":","\"app_id\":\"123\",\"type\":")),APP,USER) == O);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("\"type\":","\"app_id\":\"999\",\"type\":")),APP,USER) == ThreadsReplyGrant.Outcome.IDENTITY_MISMATCH);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD),APP,"wrong") == ThreadsReplyGrant.Outcome.IDENTITY_MISMATCH);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace(",\"threads_manage_replies\"","")),APP,USER) == ThreadsReplyGrant.Outcome.MISSING_SCOPE);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("true","false")),APP,USER) == ThreadsReplyGrant.Outcome.INVALID_TOKEN);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("\"type\":","\"expires_at\":1,\"type\":")),APP,USER) == ThreadsReplyGrant.Outcome.INVALID_TOKEN);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("\"type\":","\"data_access_expires_at\":1,\"type\":")),APP,USER) == ThreadsReplyGrant.Outcome.INVALID_TOKEN);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("\"USER\"","\"APP\"")),APP,USER) == ThreadsReplyGrant.Outcome.INVALID_TOKEN);
        check(ThreadsReplyGrant.classify(JSON.readTree("{}"),APP,USER) == ThreadsReplyGrant.Outcome.UNEXPECTED_RESPONSE);
        check(ThreadsReplyGrant.classify(JSON.readTree(GOOD.replace("\"456\"","null")),APP,USER) == ThreadsReplyGrant.Outcome.UNEXPECTED_RESPONSE);
        var success = new Fake(new Reply(200, GOOD));
        check(verify(success, true).verified());
        check(success.calls == 1);
        check(success.request.uri().getHost().equals("graph.threads.com"));
        check(success.request.uri().getPath().equals("/v1.0/debug_token"));
        check(success.request.uri().getRawQuery().equals("access_token=TH%7C123%7Cfake-app-secret&input_token=fake-user-token"));
        var retry = new Fake(new Reply(503,"{}"),new Reply(200,GOOD));
        check(verify(retry,true).verified());
        check(retry.calls == 2);
        var noRetry = new Fake(new Reply(503,"{}"));
        check(verify(noRetry,false).outcome() == ThreadsReplyGrant.Outcome.TEMPORARY_UNAVAILABLE);
        check(noRetry.calls == 1);
        var limit = new Fake(new Reply(429,"{}"));
        check(verify(limit,true).outcome() == ThreadsReplyGrant.Outcome.RATE_LIMITED);
        check(limit.calls == 1);
        var rejected = new Fake(new Reply(400,"{\"error\":{\"code\":190,\"error_subcode\":123}}"));
        var result = verify(rejected,true);
        check(result.outcome() == ThreadsReplyGrant.Outcome.PROVIDER_REJECTED && result.code()==190 && result.subcode()==123);
        check(rejected.calls == 1);
        var malformed = new Fake(new Reply(200,"not-json"));
        check(verify(malformed,true).outcome() == ThreadsReplyGrant.Outcome.UNEXPECTED_RESPONSE);
        check(malformed.calls == 1);
        var redirected = new Fake(new Reply(302,"{}"));
        check(verify(redirected,true).outcome() == ThreadsReplyGrant.Outcome.PROVIDER_REJECTED);
        check(redirected.calls == 1);
        var timeout = new Fake(new HttpTimeoutException("simulated"),new Reply(200,GOOD));
        check(verify(timeout,true).verified() && timeout.calls == 2);
        var interrupt = new Fake(new InterruptedException("simulated"));
        try {
            check(verify(interrupt,true).outcome() == ThreadsReplyGrant.Outcome.INTERRUPTED);
            check(Thread.currentThread().isInterrupted() && interrupt.calls == 1);
        } finally { Thread.interrupted(); }
        System.out.println("THREADS REPLY GRANT SMOKE PASS: " + checks);
    }

    private static ThreadsReplyGrant.Verification verify(Fake transport, boolean retry) {
        return ThreadsReplyGrant.verify(transport, JSON, APP, SECRET, USER, TOKEN, retry);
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
            // Production verifier always uses a String body handler.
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
