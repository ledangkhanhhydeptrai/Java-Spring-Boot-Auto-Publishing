package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/**
 * Uses authenticated Drive API v3 only. No HTML scraping or arbitrary URL fetches.
 */
@Component
public class GoogleDriveMediaClient implements DriveMediaPlan.Drive {
    private static final String BASE = "https://www.googleapis.com/drive/v3/files";
    private static final String FIELDS = "id,name,mimeType,size,version,md5Checksum,resourceKey,trashed,driveId,capabilities(canDownload)";
    private final HttpClient http;
    private final ObjectMapper mapper;
    private GoogleCredentials credentials;
    private final java.util.function.Supplier<String> scopedToken;

    public GoogleDriveMediaClient() {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        this.mapper = new ObjectMapper();
        this.scopedToken = null;
    }

    private GoogleDriveMediaClient(HttpClient http, ObjectMapper mapper, java.util.function.Supplier<String> scopedToken) {
        this.http = http;
        this.mapper = mapper;
        this.scopedToken = Objects.requireNonNull(scopedToken);
    }

    GoogleDriveMediaClient withWorkspaceToken(java.util.function.Supplier<String> token) {
        return new GoogleDriveMediaClient(http, mapper, token);
    }

    private synchronized String token() {
        // Scoped credential failures propagate; never switch to the default identity.
        if (scopedToken != null) {
            String value = scopedToken.get();
            if (value == null || value.isBlank())
                throw new IllegalStateException("Workspace Drive credentials unavailable");
            return value;
        }
        try {
            if (credentials == null)
                credentials = GoogleCredentials.getApplicationDefault().createScoped(List.of("https://www.googleapis.com/auth/drive.readonly"));
            credentials.refreshIfExpired();
            if (credentials.getAccessToken() == null) credentials.refresh();
            return credentials.getAccessToken().getTokenValue();
        } catch (Exception e) {
            throw new IllegalStateException("Drive read credentials unavailable; configure service account and Drive API");
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private HttpRequest request(String url, String id, String key, int seconds) {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(seconds)).header("Authorization", "Bearer " + token()).GET();
        if (key != null && !key.isBlank()) {
            if (!DriveMediaPlan.validId(id) || !DriveMediaPlan.validKey(key))
                throw new IllegalArgumentException("Invalid resource key");
            r.header("X-Goog-Drive-Resource-Keys", id + "/" + key);
        }
        return r.build();
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(GoogleDriveMediaClient.class);

    private static final class TransientReadException extends IllegalStateException {
        final DriveMediaRetryReason reason;

        TransientReadException(DriveMediaRetryReason reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    private static final class ResponseTooLargeException extends IllegalStateException {
        ResponseTooLargeException() {
            super("Drive response too large");
        }
    }

    private static boolean causedBy(Throwable ex, Class<? extends Throwable> type) {
        for (int depth = 0; ex != null && depth < 12; depth++, ex = ex.getCause()) if (type.isInstance(ex)) return true;
        return false;
    }

    static boolean temporaryHttpStatus(int status) {
        return status == 429 || (status >= 500 && status <= 599);
    }

    private byte[] read(HttpRequest request, int limit, int seconds) {
        // Error bodies are never interpreted as media or retained in memory.
        CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(request,
                info -> info.statusCode() == 200 ? new BoundedSubscriber(limit) : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = future.get(seconds, TimeUnit.SECONDS);
            if (response.statusCode() != 200)
                LOG.warn("[DRIVE CENTER] Drive read rejected http={}", response.statusCode());
            if (scopedToken != null && (response.statusCode() == 403 || response.statusCode() == 404))
                throw new com.socialhub.common.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "Workspace identity cannot read or download Drive source; check sharing and API configuration");
            if (temporaryHttpStatus(response.statusCode()))
                throw new TransientReadException(response.statusCode() == 429 ? DriveMediaRetryReason.READ_HTTP_429 : DriveMediaRetryReason.READ_HTTP_5XX);
            if (response.statusCode() != 200)
                throw new IllegalStateException("Drive API HTTP " + response.statusCode() + "; check shared access/API/quota");
            return response.body();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Drive request interrupted");
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new TransientReadException(DriveMediaRetryReason.READ_TIMEOUT);
        } catch (ExecutionException e) {
            if (Thread.currentThread().isInterrupted() || causedBy(e, InterruptedException.class)) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Drive request interrupted");
            }
            if (causedBy(e, ResponseTooLargeException.class)) throw new ResponseTooLargeException();
            if (causedBy(e, HttpTimeoutException.class))
                throw new TransientReadException(DriveMediaRetryReason.READ_TIMEOUT);
            if (causedBy(e, java.io.IOException.class)) throw new TransientReadException(DriveMediaRetryReason.READ_IO);
            LOG.warn("[DRIVE CENTER] Drive read failed reason=UNCLASSIFIED_READ_FAILURE");
            throw new IllegalStateException("Drive download/read failed or exceeded size limit");
        }
    }

    private JsonNode json(String url, String id, String key) {
        try {
            return mapper.readTree(read(request(url, id, key, 25), 4 * 1024 * 1024, 25));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Invalid Drive metadata response");
        }
    }

    private static String nullable(JsonNode n, String field) {
        JsonNode x = n.get(field);
        return x == null || x.isNull() ? null : x.asText();
    }

    private static DriveMediaPlan.FileInfo info(JsonNode n) {
        String id = nullable(n, "id"), name = nullable(n, "name"), mime = nullable(n, "mimeType");
        if (!DriveMediaPlan.validId(id) || name == null || mime == null)
            throw new IllegalStateException("Incomplete Drive metadata");
        long size = -1;
        String raw = nullable(n, "size");
        if (raw != null) size = Long.parseLong(raw);
        return new DriveMediaPlan.FileInfo(id, nullable(n, "resourceKey"), name, mime, size, nullable(n, "version"), nullable(n, "md5Checksum"), n.path("capabilities").path("canDownload").asBoolean(false), n.path("trashed").asBoolean(false), nullable(n, "driveId"));
    }

    /**
     * Parent links are read live, never accepted from a request. Only a single parent is supported.
     */
    DriveFolderGrant.Node lineage(String id, String key) {
        if (!DriveMediaPlan.validId(id)) throw new IllegalArgumentException("Invalid Drive ID");
        JsonNode n = json(BASE + "/" + id + "?supportsAllDrives=true&fields=" + enc("id,mimeType,trashed,parents,resourceKey"), id, key);
        if (!id.equals(nullable(n, "id")) || n.path("trashed").asBoolean(false))
            throw new IllegalArgumentException("Invalid or trashed Drive entry");
        JsonNode parents = n.get("parents");
        String parent = null;
        if (parents != null) {
            if (!parents.isArray() || parents.size() > 1) throw new IllegalArgumentException("Ambiguous Drive parent");
            if (parents.size() == 1) {
                parent = parents.get(0).asText();
                if (!DriveMediaPlan.validId(parent)) throw new IllegalArgumentException("Invalid Drive parent");
            }
        }
        String mime = nullable(n, "mimeType");
        if (mime == null || "application/vnd.google-apps.shortcut".equals(mime))
            throw new IllegalArgumentException("Unsupported Drive shortcut or metadata");
        return new DriveFolderGrant.Node(id, parent, DriveMediaPlan.FOLDER.equals(mime));
    }

    @Override
    public DriveMediaPlan.FileInfo get(String id, String key) {
        if (!DriveMediaPlan.validId(id)) throw new IllegalArgumentException("Invalid Drive ID");
        return info(json(BASE + "/" + id + "?supportsAllDrives=true&fields=" + enc(FIELDS), id, key));
    }

    @Override
    public List<DriveMediaPlan.FileInfo> children(DriveMediaPlan.FileInfo folder) {
        if (!DriveMediaPlan.validId(folder.id())) throw new IllegalArgumentException("Invalid folder ID");
        String url = BASE + "?q=" + enc("'" + folder.id() + "' in parents and trashed = false") + "&spaces=drive&supportsAllDrives=true&includeItemsFromAllDrives=true&pageSize=100&fields=" + enc("nextPageToken,incompleteSearch,files(" + FIELDS + ")");
        if (folder.driveId() != null && !folder.driveId().isBlank())
            url += "&corpora=drive&driveId=" + enc(folder.driveId());
        else url += "&corpora=user";
        List<DriveMediaPlan.FileInfo> all = new ArrayList<>();
        Set<String> tokens = new HashSet<>();
        String next = null;
        for (int page = 0; page < 60; page++) {
            JsonNode response = json(url + (next == null ? "" : "&pageToken=" + enc(next)), folder.id(), folder.key());
            if (response.path("incompleteSearch").asBoolean(false) || !response.path("files").isArray())
                throw new IllegalStateException("Drive folder listing incomplete");
            for (JsonNode f : response.path("files")) {
                if (all.size() >= 5000) throw new IllegalStateException("Drive folder too large");
                all.add(info(f));
            }
            next = nullable(response, "nextPageToken");
            if (next == null || next.isBlank()) return all;
            if (!tokens.add(next)) throw new IllegalStateException("Drive pagination loop");
        }
        throw new IllegalStateException("Drive pagination limit exceeded");
    }

    public void verifyRevision(DriveMediaPlan.Asset a) {
        verifyRevision(a, false);
    }

    void verifyRevision(DriveMediaPlan.Asset a, boolean optimizedThreadsImage) {
        long imageLimit = optimizedThreadsImage && "IMAGE".equals(a.type()) && CompanyThreadsImageOptimizer.supports(a.mime())
                ? CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX : CompanyMediaSizePolicy.TRANSPORT_IMAGE_MAX;
        if (!DriveMediaPlan.validId(a.driveId()) || a.size() < 1 || a.size() > ("VIDEO".equals(a.type()) ? CompanyMediaSizePolicy.THREADS_VIDEO_MAX : imageLimit))
            throw new IllegalArgumentException("Invalid download target");
        final DriveMediaPlan.FileInfo current;
        try {
            current = get(a.driveId(), a.resourceKey());
        } catch (TransientReadException ex) {
            throw new DriveMediaPlan.AssetRetryException(ex.reason);
        }
        if (!a.driveId().equals(current.id()) || current.trashed() || !current.downloadable()) {
            LOG.warn("[DRIVE CENTER] Drive asset rejected reason=IDENTITY_OR_ACCESS_CHANGED");
            throw new IllegalStateException("Drive revision or access changed; preview again");
        }
        if (!Objects.equals(a.version(), current.version()) || !Objects.equals(a.md5(), current.md5())
                || current.size() != a.size() || !Objects.equals(a.mime(), current.mime()))
            throw new DriveMediaPlan.AssetRetryException(DriveMediaRetryReason.REVISION_CHANGED);
    }

    public byte[] download(DriveMediaPlan.Asset a) {
        return download(a, false);
    }

    byte[] download(DriveMediaPlan.Asset a, boolean optimizedThreadsImage) {
        if (a.size() > CompanyMediaSizePolicy.TRANSPORT_VIDEO_MAX)
            throw new IllegalArgumentException("Byte-array download limit exceeded");
        verifyRevision(a, optimizedThreadsImage);
        final byte[] data;
        try {
            data = read(request(BASE + "/" + a.driveId() + "?alt=media&supportsAllDrives=true", a.driveId(), a.resourceKey(), 90), Math.toIntExact(a.size()), 90);
        } catch (TransientReadException ex) {
            throw new DriveMediaPlan.AssetRetryException(ex.reason);
        } catch (ResponseTooLargeException ex) {
            throw new DriveMediaPlan.AssetRetryException(DriveMediaRetryReason.SIZE_CHANGED);
        }
        DriveMediaPlan.validateBytes(a, data);
        return data;
    }

    /**
     * Server-owned file only; never returns an unverified or partially downloaded video.
     */
    void downloadLargeVideo(DriveMediaPlan.Asset a, java.nio.file.Path target) throws java.io.IOException {
        if (!"VIDEO".equals(a.type()) || a.size() <= CompanyMediaSizePolicy.TRANSPORT_VIDEO_MAX
                || a.size() > CompanyMediaSizePolicy.THREADS_VIDEO_MAX)
            throw new IllegalArgumentException("Invalid large video target");
        verifyRevision(a);
        int seconds = 600;
        try (var sink = new BoundedVideoBody(target, a.size())) {
            var req = request(BASE + "/" + a.driveId() + "?alt=media&supportsAllDrives=true", a.driveId(), a.resourceKey(), seconds);
            CompletableFuture<HttpResponse<Long>> future = http.sendAsync(req, info ->
                    info.statusCode() == 200 ? sink : HttpResponse.BodySubscribers.replacing(0L));
            try {
                var response = future.get(seconds, TimeUnit.SECONDS);
                if (response.statusCode() != 200)
                    LOG.warn("[DRIVE CENTER] Drive read rejected http={}", response.statusCode());
                if (scopedToken != null && (response.statusCode() == 403 || response.statusCode() == 404))
                    throw new com.socialhub.common.ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "Workspace identity cannot download Drive source");
                if (response.statusCode() != 200)
                    throw new IllegalStateException("Drive API HTTP " + response.statusCode());
                if (response.body() != a.size()) throw new IllegalStateException("Incomplete large video");
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Drive request interrupted");
            } catch (TimeoutException | ExecutionException e) {
                future.cancel(true);
                throw new IllegalStateException("Large Drive download failed or timed out");
            }
        }
        BoundedVideoBody.verify(target, a.size(), a.md5());
        verifyRevision(a);
    }

    // Cancel during streaming (not after reading an unlimited response into memory).
    static final class BoundedSubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final int limit;
        private Flow.Subscription subscription;

        BoundedSubscriber(int limit) {
            this.limit = limit;
        }

        public CompletionStage<byte[]> getBody() {
            return body;
        }

        public void onSubscribe(Flow.Subscription s) {
            if (subscription != null) {
                s.cancel();
                return;
            }
            subscription = s;
            s.request(1);
        }

        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            try {
                for (ByteBuffer b : buffers) {
                    if ((long) out.size() + b.remaining() > limit) throw new ResponseTooLargeException();
                    byte[] part = new byte[b.remaining()];
                    b.get(part);
                    out.writeBytes(part);
                }
                subscription.request(1);
            } catch (RuntimeException e) {
                subscription.cancel();
                body.completeExceptionally(e);
            }
        }

        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        public void onComplete() {
            body.complete(out.toByteArray());
        }
    }
}
