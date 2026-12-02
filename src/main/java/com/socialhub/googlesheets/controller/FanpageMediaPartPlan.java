package com.socialhub.googlesheets.controller;

import com.socialhub.media.drive.DriveMediaPlan;
import com.socialhub.media.service.implement.CloudinaryImageUrl;
import java.util.*;

/** Read-only grouping. No provider publishing, schedule or job side effects. */
public final class FanpageMediaPartPlan {
    private FanpageMediaPartPlan() {}
    public record Part(int number, String type, List<DriveMediaPlan.Asset> assets, String key) {}
    public record Plan(String fingerprint, int images, int videos, List<Part> parts) {}

    public static Plan plan(UUID workspace, UUID connection, int row, String content,
                            String explicitType, String sourceFingerprint,
                            List<DriveMediaPlan.Asset> assets, int maxImages) {
        Objects.requireNonNull(workspace); Objects.requireNonNull(connection);
        Objects.requireNonNull(assets); Objects.requireNonNull(sourceFingerprint);
        if (row < 2 || row > 10001 || content == null || content.isBlank() || maxImages < 1 || maxImages > 10)
            throw new IllegalArgumentException("Invalid row, content or image limit");
        String type = Objects.toString(explicitType, "").strip().toUpperCase(Locale.ROOT);
        if (!Set.of("", "TEXT", "IMAGE", "VIDEO", "REEL").contains(type))
            throw new IllegalArgumentException("Unsupported explicit media type");
        List<DriveMediaPlan.Asset> images = new ArrayList<>(), videos = new ArrayList<>();
        Set<String> identities = new HashSet<>();
        StringBuilder signature = new StringBuilder();
        append(signature, workspace, connection, row, content, type, sourceFingerprint, maxImages);
        for (var asset : assets) {
            if (asset == null) throw new IllegalArgumentException("Missing media");
            boolean image = "IMAGE".equals(asset.type());
            if (!image && !"VIDEO".equals(asset.type())) throw new IllegalArgumentException("Unsupported media type");
            String identity;
            if (asset.driveId() != null) {
                if (!DriveMediaPlan.validId(asset.driveId()) || asset.version() == null || asset.md5() == null)
                    throw new IllegalArgumentException("Missing Drive revision");
                identity = "drive:" + asset.driveId();
            } else {
                if (!(image ? CloudinaryImageUrl.isDirectImageUrl(asset.publicUrl()) : DriveMediaPlan.videoUrl(asset.publicUrl())))
                    throw new IllegalArgumentException("Invalid Cloudinary delivery URL");
                identity = "url:" + asset.publicUrl();
            }
            if (!identities.add(identity)) throw new IllegalArgumentException("Duplicate media in resolved plan");
            append(signature, identity, asset.version(), asset.md5(), asset.type(), asset.publicUrl());
            (image ? images : videos).add(asset);
        }
        if (("TEXT".equals(type) && !assets.isEmpty()) || ("IMAGE".equals(type) && (images.isEmpty() || !videos.isEmpty())) ||
            (Set.of("VIDEO", "REEL").contains(type) && (videos.isEmpty() || !images.isEmpty())))
            throw new IllegalArgumentException("Explicit media type conflicts with source");
        String fingerprint = DriveMediaPlan.sha256(signature.toString());
        List<Part> parts = new ArrayList<>();
        if (assets.isEmpty()) add(parts, fingerprint, "TEXT", List.of());
        for (int i = 0; i < images.size(); i += maxImages)
            add(parts, fingerprint, "IMAGE", images.subList(i, Math.min(i + maxImages, images.size())));
        for (var video : videos) add(parts, fingerprint, "REEL".equals(type) ? "REEL" : "VIDEO", List.of(video));
        return new Plan(fingerprint, images.size(), videos.size(), List.copyOf(parts));
    }
    private static void add(List<Part> parts, String fingerprint, String type, List<DriveMediaPlan.Asset> assets) {
        int number = parts.size() + 1;
        parts.add(new Part(number, type, List.copyOf(assets), DriveMediaPlan.sha256(fingerprint + ":" + number + ":" + type)));
    }
    private static void append(StringBuilder s, Object... values) {
        for (Object v : values) { String x = Objects.toString(v, ""); s.append(x.length()).append(':').append(x).append(';'); }
    }
}
