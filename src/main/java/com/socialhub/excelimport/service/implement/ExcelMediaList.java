package com.socialhub.excelimport.service.implement;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.socialhub.media.service.implement.CloudinaryImageUrl;

/** Draft import only: preserve every URL in D then E. Never fetch a URL here. */
public final class ExcelMediaList {
    private ExcelMediaList() {}
    public record Item(String sourceUrl, String publicUrl, String mediaType) {}

    public static List<Item> parse(String first, String second, String explicitType) {
        boolean reel = "REEL".equalsIgnoreCase(explicitType == null ? "" : explicitType.trim());
        List<Item> items = new ArrayList<>();
        for (String cell : new String[]{first, second}) {
            if (cell == null) continue;
            for (String line : cell.split("\\r?\\n", -1)) {
                String url = line.trim();
                if (url.isEmpty()) continue;
                items.add(classify(url));
            }
        }
        if (reel) {
            if (items.size() != 1 || !"VIDEO".equals(items.get(0).mediaType()))
                throw new IllegalArgumentException("REEL requires exactly one video URL");
            Item video = items.get(0);
            return List.of(new Item(video.sourceUrl(), video.publicUrl(), "REEL"));
        }
        return List.copyOf(items);
    }

    private static Item classify(String url) {
        URI uri;
        try { uri = URI.create(url); }
        catch (IllegalArgumentException ex) { throw new IllegalArgumentException("Invalid media URL; put one URL on each line"); }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null ||
                uri.getUserInfo() != null || uri.getPort() != -1 || uri.getRawFragment() != null)
            throw new IllegalArgumentException("Media URL must be an HTTPS delivery or Google Drive URL");
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (CloudinaryImageUrl.isDirectImageUrl(url)) return new Item(url, url, "IMAGE");
        if ("res.cloudinary.com".equals(host)) {
            String path = uri.getRawPath();
            if (path != null && uri.getRawQuery() == null && !path.contains("%") && !path.contains("\\") &&
                    path.matches("/[^/]+/video/upload/.+") && java.util.Arrays.stream(path.split("/", -1)).noneMatch(p -> p.equals(".") || p.equals("..")) && !path.endsWith("/"))
                return new Item(url, url, "VIDEO");
            throw new IllegalArgumentException("Use a direct Cloudinary image/upload or video/upload URL");
        }
        if (host.equals("drive.google.com") || host.equals("www.drive.google.com"))
            return new Item(url, null, "IMAGE"); // legacy image preparation; downloader checks actual bytes
        throw new IllegalArgumentException("Unsupported media source; use Cloudinary or Google Drive image links");
    }
}
