package com.socialhub.threads;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;

/** Machine evidence for one ambiguous Company publish. Never grants retry authorization. */
final class CompanyThreadsPublishRecovery {
    static final String PREFIX = "COMPANY_THREADS_HTTP5XX_V1|";
    private CompanyThreadsPublishRecovery() {}

    record Proof(String container, String account, OffsetDateTime submitted, String snapshot) {
        String encode() {
            return PREFIX + container + "|" + account + "|" + submitted + "|" + snapshot;
        }
    }

    record Match(String id, String url, OffsetDateTime timestamp) {}
    record Listed(String id, String text, String url, String type, OffsetDateTime timestamp) {}

    /** Own posts are expected newest first. A truncated/ambiguous page is not proof. */
    static Listed unique(Proof proof, String text, List<Listed> posts, boolean more, OffsetDateTime now) {
        Listed match=null;
        OffsetDateTime previous=null;
        boolean older=false;
        for(Listed item:posts){
            if(item.timestamp()==null || (previous!=null && item.timestamp().isAfter(previous))) return null;
            previous=item.timestamp();
            if(item.timestamp().isBefore(proof.submitted().minusSeconds(2))) older=true;
            if(!text.equals(item.text()) || !within(proof,item.timestamp(),now)) continue;
            if(match!=null || !numeric(item.id())) return null;
            match=item;
        }
        return more && !older ? null : match;
    }

    static Proof proof(String container, String account, OffsetDateTime submitted, String text, String media) {
        if (!numeric(container) || !numeric(account) || submitted == null
                || text == null || text.isBlank() || media == null) return null;
        return new Proof(container, account, submitted, hash(text, media));
    }

    static Proof parse(String value) {
        if (value == null || !value.startsWith(PREFIX) || value.length() > 256) return null;
        try {
            String[] fields = value.substring(PREFIX.length()).split("\\|", -1);
            if (fields.length != 4 || !numeric(fields[0]) || !numeric(fields[1])
                    || !fields[3].matches("[a-f0-9]{64}")) return null;
            return new Proof(fields[0], fields[1], OffsetDateTime.parse(fields[2]), fields[3]);
        } catch (RuntimeException ex) { return null; }
    }

    static boolean eligible(Proof p, OffsetDateTime now, String account, String text, String media) {
        return p != null && now != null && !now.isBefore(p.submitted())
                && now.isBefore(p.submitted().plusMinutes(15))
                && p.account().equals(account) && text != null && !text.isBlank()
                && media != null && p.snapshot().equals(hash(text, media));
    }

    static OffsetDateTime timestamp(String value) {
        try {
            return OffsetDateTime.parse(value.replaceFirst("([+-][0-9]{2})([0-9]{2})$", "$1:$2"));
        } catch (RuntimeException ex) { return null; }
    }

    // The photographed example was published one second after submission. Bound matching
    // to a narrow window, with just two seconds of clock/second precision tolerance.
    static boolean within(Proof p, OffsetDateTime timestamp, OffsetDateTime now) {
        return p != null && timestamp != null && !timestamp.isBefore(p.submitted().minusSeconds(2))
                && !timestamp.isAfter(p.submitted().plusSeconds(120)) && !timestamp.isAfter(now);
    }

    static String mediaType(List<String> media) {
        if (media.isEmpty()) return "TEXT";
        if (media.size() > 1) return "CAROUSEL_ALBUM";
        return media.getFirst();
    }

    static boolean numeric(String value) {
        return value != null && value.matches("[0-9]{1,32}");
    }

    private static String hash(String text, String media) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(text.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return HexFormat.of().formatHex(digest.digest(media.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}
