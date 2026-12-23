package com.socialhub.googlesheets.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static com.socialhub.googlesheets.service.GoogleSheetsReadGuard.Operation.*;
import static com.socialhub.googlesheets.service.GoogleSheetsReadGuard.Quota.*;

public final class GoogleSheetsReadGuardSmoke {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private static void rejected(Runnable call, HttpStatus status) {
        try { call.run(); throw new AssertionError("expected rejection"); }
        catch (ApiException e) { check(e.status == status); }
    }
    public static void main(String[] args) throws Exception {
        limits();
        cooldown();
        concurrency();
        metadata();
        System.out.println("PASS: identity/global rolling windows, shared ADC, concurrency, user/project/unknown 429 backoff, Retry-After, no early resume, quota classification, exact gid metadata.");
    }

    static void limits() {
        var clock = new AtomicLong(-1_000_000); // nanoTime need not be positive
        var guard = new GoogleSheetsReadGuard(2, 3, clock::get);
        var a = new GoogleSheetsReadGuard.Scope(UUID.randomUUID(), true);
        var b = new GoogleSheetsReadGuard.Scope(UUID.randomUUID(), true);
        for(int i=0;i<100;i++) guard.check(a, METADATA);
        guard.admit(a, METADATA); guard.admit(a, VALUES);
        rejected(() -> guard.admit(a, VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        guard.admit(b, APPROVAL_COLUMN);
        rejected(() -> guard.admit(b, ACCOUNT_SETTINGS), HttpStatus.SERVICE_UNAVAILABLE);
        clock.addAndGet(59_999);
        rejected(() -> guard.admit(a, VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        clock.incrementAndGet();
        guard.admit(a, VALUES);
        var adc = new GoogleSheetsReadGuard(1, 3, clock::get);
        adc.admit(new GoogleSheetsReadGuard.Scope(a.workspace(), false), VALUES);
        rejected(() -> adc.admit(new GoogleSheetsReadGuard.Scope(b.workspace(), false), VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        adc.admit(a, METADATA);
        try { new GoogleSheetsReadGuard(61, 200); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { }
    }

    static void cooldown() {
        var clock = new AtomicLong(0);
        var guard = new GoogleSheetsReadGuard(40, 200, clock::get);
        var a = new GoogleSheetsReadGuard.Scope(UUID.randomUUID(), true);
        var b = new GoogleSheetsReadGuard.Scope(UUID.randomUUID(), true);
        guard.admit(a, METADATA);
        guard.observe(a, METADATA, 429, USER, 0);
        guard.observe(a, VALUES, 200, UNKNOWN, 0); // older in-flight success
        rejected(() -> guard.admit(a, VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        guard.admit(b, METADATA);
        clock.addAndGet(60_000);
        guard.admit(a, METADATA);
        guard.observe(a, METADATA, 429, UNKNOWN, 0); // second consecutive limit
        clock.addAndGet(119_999);
        rejected(() -> guard.admit(a, VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        clock.incrementAndGet();
        guard.admit(a, VALUES);
        guard.observe(a, VALUES, 200, UNKNOWN, 0);
        guard.admit(a, VALUES);
        guard.observe(a, VALUES, 429, PROJECT, 90_000);
        rejected(() -> guard.admit(b, VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        clock.addAndGet(89_999);
        rejected(() -> guard.admit(b, VALUES), HttpStatus.SERVICE_UNAVAILABLE);
        clock.incrementAndGet();
        guard.admit(b, VALUES);
        guard.observe(b, VALUES, 503, UNKNOWN, 0);
        guard.admit(b, VALUES); // 5xx is logged, existing scheduler owns retry
        check(GoogleSheetsReadGuard.retryAfterMillis("90", Instant.EPOCH) == 90_000);
        check(GoogleSheetsReadGuard.retryAfterMillis("bad", Instant.EPOCH) == 0);
        check(GoogleSheetsReadGuard.retryAfterMillis("Thu, 1 Jan 1970 00:01:00 GMT", Instant.EPOCH) == 60_000);
    }

    static void concurrency() throws Exception {
        var clock = new AtomicLong(0);
        var guard = new GoogleSheetsReadGuard(40, 200, clock::get);
        var scope = new GoogleSheetsReadGuard.Scope(UUID.randomUUID(), true);
        var allowed = new AtomicInteger();
        var refused = new AtomicInteger();
        var ready = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(12)) {
            var futures = new java.util.ArrayList<Future<?>>();
            for(int i=0;i<100;i++) futures.add(executor.submit(() -> {
                try {
                    ready.await();
                    guard.admit(scope, VALUES); allowed.incrementAndGet();
                } catch (ApiException ex) {
                    check(ex.status == HttpStatus.SERVICE_UNAVAILABLE); refused.incrementAndGet();
                } catch (InterruptedException ex) { throw new IllegalStateException(ex); }
            }));
            ready.countDown();
            for(var f:futures) f.get(10, TimeUnit.SECONDS);
        }
        check(allowed.get() == 40 && refused.get() == 60);
    }

    static void metadata() throws Exception {
        var mapper = new ObjectMapper();
        check(GoogleSheetsPreviewService.quotaKind(mapper,
                "{\"error\":{\"details\":[{\"metadata\":{\"quota_limit\":\"ReadRequestsPerMinutePerUser\"}}]}}") == USER);
        check(GoogleSheetsPreviewService.quotaKind(mapper,
                "{\"error\":{\"details\":[{\"metadata\":{\"quota_limit\":\"ReadRequestsPerMinutePerProject\"}}]}}".getBytes(java.nio.charset.StandardCharsets.UTF_8)) == PROJECT);
        check(GoogleSheetsPreviewService.quotaKind(mapper, "not json") == UNKNOWN);
        var snapshot = mapper.readTree("""
            {"properties":{"title":"Document"},"sheets":[
              {"properties":{"sheetId":1,"title":"Other","sheetType":"GRID","gridProperties":{"rowCount":100,"columnCount":26}}},
              {"properties":{"sheetId":99,"title":"Lập lịch post","sheetType":"GRID","gridProperties":{"rowCount":500,"columnCount":25}}}
            ]}
            """);
        var result = GoogleSheetsPreviewService.tabGrid(snapshot, 99);
        check(result.tabName().equals("Lập lịch post") && result.bounds().rowCount()==500 && result.bounds().columnCount()==25);
        rejected(() -> GoogleSheetsPreviewService.tabGrid(snapshot, 42), HttpStatus.NOT_FOUND);
        var duplicate = mapper.readTree("""
            {"sheets":[
              {"properties":{"sheetId":99,"title":"A","sheetType":"GRID","gridProperties":{"rowCount":100,"columnCount":25}}},
              {"properties":{"sheetId":99,"title":"B","sheetType":"GRID","gridProperties":{"rowCount":200,"columnCount":25}}}
            ]}
            """);
        rejected(() -> GoogleSheetsPreviewService.tabGrid(duplicate, 99), HttpStatus.BAD_REQUEST);
    }
}
