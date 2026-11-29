package com.socialhub.grouppublishingtask.dispatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Ordered snapshot of DB text and media references, not remote bytes.
 */
final class UnipilePilotPayload {
    static final int MAX_IMAGES = 2;

    record MediaRef(String type, String url) {
    }

    record Candidate(UUID postId, String externalGroupId, String text, String status, boolean due,
                     boolean approved, List<MediaRef> media, String sha256) {
        Candidate {
            media = List.copyOf(media);
        }

        int mediaCount() {
            return media.size();
        }

        String mediaType() {
            return media.isEmpty() ? null : media.getFirst().type();
        }

        String mediaUrl() {
            return media.isEmpty() ? null : media.getFirst().url();
        }

        boolean hasMedia() {
            return !media.isEmpty();
        }

        boolean eligibleText() {
            return approved && !hasMedia() && text != null && !text.isBlank();
        }

        boolean eligibleMedia() {
            return hasMedia() && "OK".equals(diagnosis());
        }

        String diagnosis() {
            if (!approved) return "NOT_APPROVED_OR_POST_STATUS";
            if (text == null || (!hasMedia() && text.isBlank())) return "EMPTY_CONTENT";
            if (!hasMedia()) return "OK";
            if (media.size() > MAX_IMAGES) return "TOO_MANY_MEDIA";
            if (media.size() > 1 && media.stream().anyMatch(m -> !"IMAGE".equals(m.type())))
                return "MIXED_OR_MULTIPLE_VIDEO";
            for (var m : media) {
                if (!"IMAGE".equals(m.type()) && !"VIDEO".equals(m.type())) return "UNSUPPORTED_MEDIA_TYPE";
                if (!UnipileMediaResolver.allowedReference(m.url(), m.type())) return "INVALID_MEDIA_URL";
            }
            return "OK";
        }
    }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String snapshot(String text, int count, String type, String url) {
        if (count == 0) return hash(text == null ? "" : text);
        return hash("MEDIA-V1|" + count + "|" + frame(text) + frame(type) + frame(url));
    }

    static String snapshot(String text, List<MediaRef> media) {
        if (media.size() <= 1)
            return snapshot(text, media.size(), media.isEmpty() ? null : media.getFirst().type(), media.isEmpty() ? null : media.getFirst().url());
        var b = new StringBuilder("MEDIA-V2|").append(media.size()).append('|').append(frame(text));
        for (var m : media) b.append(frame(m.type())).append(frame(m.url()));
        return hash(b.toString());
    }

    private static String frame(String v) {
        return v == null ? "-1:" : v.length() + ":" + v;
    }

    static List<Candidate> load(JdbcTemplate db, UUID workspace, UUID group, UUID task) {
        return db.query("""
                SELECT p.id,g.external_group_id,p.content,t.status,
                       COALESCE(t.scheduled_at<=now(),false),
                       COALESCE(p.approval_status='APPROVED' AND p.status IN ('READY','SCHEDULED','PUBLISHED'),false),
                       m.types,m.urls
                FROM group_publishing_tasks t JOIN facebook_groups g ON g.id=t.facebook_group_id
                JOIN posts p ON p.id=t.post_id AND p.workspace_id=g.workspace_id
                LEFT JOIN LATERAL (SELECT array_agg(media_type::text ORDER BY display_order,id) AS types,
                          array_agg(COALESCE(NULLIF(btrim(public_url),''),source_url)::text ORDER BY display_order,id) AS urls
                          FROM post_media WHERE post_id=p.id) m ON true
                WHERE g.workspace_id=? AND g.id=? AND t.id=?
                """, (rs, n) -> {
            String text = rs.getString(3);
            var media = new java.util.ArrayList<MediaRef>();
            var ta = rs.getArray(7);
            var ua = rs.getArray(8);
            try {
                if (ta != null && ua != null) {
                    Object[] types = (Object[]) ta.getArray(), urls = (Object[]) ua.getArray();
                    if (types.length != urls.length) throw new java.sql.SQLException("Media snapshot mismatch");
                    for (int i = 0; i < types.length; i++) media.add(new MediaRef((String) types[i], (String) urls[i]));
                } else if (ta != null || ua != null) throw new java.sql.SQLException("Media snapshot mismatch");
            } finally {
                if (ta != null) ta.free();
                if (ua != null) ua.free();
            }
            return new Candidate(rs.getObject(1, UUID.class), rs.getString(2), text,
                    rs.getString(4), rs.getBoolean(5), rs.getBoolean(6), media, snapshot(text, media));
        }, workspace, group, task);
    }
}
