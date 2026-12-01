package com.socialhub.grouppublishingtask.dispatch;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;

/**
 * The text and single-media API shape validated by the operator. No application-level POST retry.
 */
final class UnipilePilotClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UnipilePilotClient.class);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String key, account;
    private final java.util.function.BiConsumer<Integer, String> onStatus;

    UnipilePilotClient(String key, String account) {
        this(key, account, (status, retryAfter) -> {
        });
    }

    UnipilePilotClient(String key, String account, java.util.function.BiConsumer<Integer, String> onStatus) {
        if (key == null || key.isBlank() || account == null || !account.matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalArgumentException("Unipile credentials missing or invalid");
        this.key = key;
        this.account = account;
        this.onStatus = onStatus;
    }

    GroupProductionPublisher.Result publish(String group, String text) {
        return publish(group, text, null);
    }

    static Map<String, Object> payload(String text, UnipileMediaResolver.Attachment media) {
        if (text == null || (text.isBlank() && media == null)) throw new IllegalArgumentException("Empty post");
        return media == null ? Map.of("text", text) : Map.of("text", text, "attachments", List.of(media.json()));
    }

    GroupProductionPublisher.Result publish(String group, String text, UnipileMediaResolver.Attachment media) {
        return publishAll(group, text, media == null ? List.of() : List.of(media));
    }

    static void validateMedia(List<UnipileMediaResolver.Attachment> media) {
        if (media.stream().mapToLong(UnipileMediaResolver.Attachment::size).sum() > UnipileMediaResolver.MAX_BYTES
                || (media.size() > 1 && media.stream().anyMatch(a -> !a.contentType().startsWith("image/"))))
            throw new IllegalArgumentException("Unsupported media combination or size");
    }

    GroupProductionPublisher.Result publishAll(String group, String text, List<UnipileMediaResolver.Attachment> media) {
        var unknown = new GroupProductionPublisher.Result(GroupProductionPublisher.Outcome.NEEDS_REVIEW, null);
        if (group == null || !group.matches("[0-9]+") || text == null || (text.isBlank() && media.isEmpty()))
            return unknown;
        try {
            validateMedia(media);
            var builder = HttpRequest.newBuilder(URI.create("https://api.unipile.com/v2/" + account + "/groups/" + group + "/posts"))
                    .timeout(Duration.ofSeconds(media.isEmpty() ? 45 : 600)).header("X-API-KEY", key).header("Accept", "application/json");
            if (media.size() > 1 || (!media.isEmpty() && media.getFirst().multipart())) {
                String boundary = "SocialHub-" + java.util.UUID.randomUUID();
                builder.header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(multipartAll(text, media, boundary));
            } else builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload(text, media.isEmpty() ? null : media.getFirst())), StandardCharsets.UTF_8));
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            log.info("Unipile POST completed: HTTP={}, mediaCount={}", response.statusCode(), media.size());
            onStatus.accept(response.statusCode(), response.headers().firstValue("Retry-After").orElse(""));
            return parse(response.statusCode(), response.body(), group, text);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Unipile POST interrupted; outcome unknown");
            return unknown;
        } catch (Exception failure) {
            log.warn("Unipile request exception: {}", failure.getClass().getSimpleName());
            return unknown;
        }
    }

    static HttpRequest.BodyPublisher multipart(String text, UnipileMediaResolver.Attachment media, String boundary) {
        return multipartAll(text, List.of(media), boundary);
    }

    static HttpRequest.BodyPublisher multipartAll(String text, List<UnipileMediaResolver.Attachment> media, String boundary) {
        validateMedia(media);
        if (!boundary.matches("[A-Za-z0-9-]{1,70}") || media.isEmpty())
            throw new IllegalArgumentException("Invalid multipart fields");
        var parts = new ArrayList<HttpRequest.BodyPublisher>();
        parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"text\"\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n" + text, StandardCharsets.UTF_8));
        for (int i = 0; i < media.size(); i++) {
            var a = media.get(i);
            if (!a.filename().matches("[A-Za-z0-9.]+") || !java.util.Set.of("image/jpeg", "image/png", "video/mp4").contains(a.contentType()))
                throw new IllegalArgumentException("Invalid multipart fields");
            parts.add(HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"attachments[" + i + "]\"; filename=\"" + a.filename() + "\"\r\nContent-Type: " + a.contentType() + "\r\n\r\n", StandardCharsets.UTF_8));
            parts.add(HttpRequest.BodyPublishers.ofByteArray(a.bytes()));
        }
        parts.add(HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n", StandardCharsets.UTF_8));
        return HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new));
    }

    GroupProductionPublisher.Result parse(int status, String body, String group, String text) {
        var unknown = new GroupProductionPublisher.Result(GroupProductionPublisher.Outcome.NEEDS_REVIEW, null);
        // Even non-2xx is conservatively unknown until provider failure semantics are verified.
        if (status < 200 || status >= 300) {
            log.warn("Unipile response not confirmed: HTTP={}", status);
            return unknown;
        }
        try {
            var node = json.readTree(body);
            String id = node.path("id").asText(""), link = node.path("share_url").asText("");
            log.info("Unipile response checks: postObject={}, idFormat={}, groupLink={}, textMatches={}",
                    "Post".equals(node.path("object").asText()), id.matches("[0-9]+_[0-9]+"),
                    GroupPublicationLink.matches(group, link), text.equals(node.path("text").asText()));
            if (!"Post".equals(node.path("object").asText()) || !id.matches("[0-9]+_[0-9]+")
                    || !GroupPublicationLink.matches(group, link) || !text.equals(node.path("text").asText())
                    || !URI.create(link).getPath().replaceAll("/$", "").endsWith("/" + id.substring(id.indexOf('_') + 1)))
                return unknown;
            return new GroupProductionPublisher.Result(GroupProductionPublisher.Outcome.PUBLISHED, link, id);
        } catch (Exception invalid) {
            log.warn("Unipile response parsing failed: {}", invalid.getClass().getSimpleName());
            return unknown;
        }
    }
}
