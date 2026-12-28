package com.socialhub.media.service.implement;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** Versioned Company Threads delivery profile. Original assets and receipts are immutable. */
public final class ThreadsVideoProfile {
    public static final String TRANSFORMATION = "ac_aac,af_44100,br_5m,c_limit,f_mp4,vc_h264,w_1280";
    private static final String KEY = "drive_v2_[a-f0-9]{64}";
    private static final Pattern RANGE = Pattern.compile("bytes 0-1023/([1-9][0-9]{0,9})");
    private static final long MAX_BYTES = 1_000_000_000L;
    private ThreadsVideoProfile() {}

    public record Delivery(String publicId, String url, boolean alreadyNormalized) {}

    public static String variantKey(String originalKey) {
        if (originalKey == null || !originalKey.matches(KEY)) throw new IllegalArgumentException("Invalid Drive key");
        try {
            return "drive_v2_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((originalKey + "|company-threads-video-h264-v1").getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Separate receipt namespace: never confuse legacy originals with locally prepared bytes. */
    public static String localVariantKey(String originalKey) {
        if (originalKey == null || !originalKey.matches(KEY)) throw new IllegalArgumentException("Invalid Drive key");
        try {
            return "drive_v2_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((originalKey + "|company-threads-local-video-v1").getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {throw new IllegalStateException(ex);}
    }

    public static String localPublicId(String key) {
        if (key == null || !key.matches(KEY)) throw new IllegalArgumentException("Invalid local video key");
        return "threads_local_" + key;
    }

    public static boolean localReceipt(String cloud,String key,String url) {
        try {
            if (cloud==null || !cloud.matches("[A-Za-z0-9_-]+")) return false;
            URI u=URI.create(url);
            return "https".equals(u.getScheme()) && "res.cloudinary.com".equals(u.getHost())
                    && u.getPort()==-1 && u.getUserInfo()==null && u.getRawQuery()==null && u.getRawFragment()==null
                    && u.getRawPath().matches("/"+Pattern.quote(cloud)+"/video/upload/v[0-9]+/socialhub/videos/"
                        +Pattern.quote(localPublicId(key))+"\\.mp4");
        }catch(RuntimeException ex){return false;}
    }

    /** Only accept our configured Cloudinary cloud and stable Drive video public IDs.
     * An already transformed URL may have an operator-created mapping key. */
    public static Delivery delivery(String cloud, String originalKey, String url) {
        if (cloud == null || !cloud.matches("[A-Za-z0-9_-]+") || originalKey == null || !originalKey.matches(KEY))
            throw new IllegalArgumentException("Invalid video mapping");
        URI u = URI.create(url);
        String prefix = "/" + cloud + "/video/upload/";
        if (!"https".equals(u.getScheme()) || !"res.cloudinary.com".equals(u.getHost())
                || u.getPort() != -1 || u.getUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null
                || u.getRawPath() == null || !u.getRawPath().startsWith(prefix))
            throw new IllegalArgumentException("Invalid Cloudinary video origin");
        String path = u.getRawPath().substring(prefix.length());
        boolean normalized = path.startsWith(TRANSFORMATION + "/");
        if (normalized) path = path.substring(TRANSFORMATION.length() + 1);
        var match = Pattern.compile("(v[0-9]+/)(socialhub/videos/(" + KEY + "))\\.(mp4|mov)").matcher(path);
        if (!match.matches() || (!normalized && !originalKey.equals(match.group(3)))
                || (normalized && !"mp4".equals(match.group(4))))
            throw new IllegalArgumentException("Invalid Cloudinary Drive video receipt");
        return new Delivery(match.group(2), "https://res.cloudinary.com" + prefix + TRANSFORMATION + "/"
                + match.group(1) + match.group(2) + ".mp4", normalized);
    }

    /** A streaming HTTP 200, a zero-length HEAD, or a partial transformation is not ready. */
    public static boolean completeRange(int status, String type, String range, String length, byte[] prefix) {
        if (status != 206 || type == null || range == null || !"1024".equals(length)
                || prefix == null || prefix.length != 1024) return false;
        String mime = type.toLowerCase(Locale.ROOT);
        if (!mime.split(";", 2)[0].strip().equals("video/mp4")
                || !mime.matches(".*;\\s*codecs\\s*=\\s*\"?avc1(?:[.a-f0-9]*)(?:[,\";\\s].*)?$")) return false;
        var m = RANGE.matcher(range);
        if (!m.matches()) return false;
        long total = Long.parseLong(m.group(1));
        return total >= 1024 && total <= MAX_BYTES
                && prefix[4] == 'f' && prefix[5] == 't' && prefix[6] == 'y' && prefix[7] == 'p';
    }
}
