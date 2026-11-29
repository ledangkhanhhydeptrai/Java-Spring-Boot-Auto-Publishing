package com.socialhub.media;

import java.util.*;

import static com.socialhub.threads.ThreadsPublishingService.*;

public class TestMedia {
    static int passed;
    static final String IMAGE = "https://res.cloudinary.com/demo/image/upload/a.jpg";
    static final String VIDEO = "https://res.cloudinary.com/demo/video/upload/b.mp4";

    static MediaItem m(String t, String url) {
        return new MediaItem(UUID.randomUUID(), url, t);
    }

    static void check(boolean b, String n) {
        if (!b) throw new AssertionError(n);
        passed++;
        System.out.println("PASS " + n);
    }

    static void accepts(List<MediaItem> m, boolean mode, String n) {
        validateMedia(m, mode);
        check(true, n);
    }

    static void rejects(List<MediaItem> m, boolean mode, String n) {
        try {
            validateMedia(m, mode);
        } catch (IllegalArgumentException e) {
            check(true, n);
            return;
        }
        throw new AssertionError(n);
    }

    public static void main(String[] args) {
        var i = m("IMAGE", IMAGE);
        var v = m("VIDEO", VIDEO);
        var r = m("REEL", VIDEO);
        accepts(List.of(), true, "text");
        accepts(List.of(i), true, "single image");
        accepts(List.of(v), true, "single video");
        accepts(List.of(i, i, i, i), true, "four images");
        accepts(List.of(v, v), true, "two videos");
        accepts(List.of(i, v, v, i), true, "mixed media");
        accepts(List.of(r), true, "single reel");
        rejects(List.of(i, r), true, "reject reel mixed");
        rejects(List.of(r, r), true, "reject multiple reels");
        accepts(Collections.nCopies(20, i), true, "20 items");
        rejects(Collections.nCopies(21, i), true, "21 items rejected");
        rejects(List.of(i, v), false, "legacy mixed rejected");
        rejects(List.of(v, v), false, "legacy multiple video rejected");
        rejects(List.of(m("IMAGE", VIDEO)), true, "type URL mismatch");
        rejects(List.of(m("VIDEO", "https://example.com/a.mp4")), true, "unapproved host");
        rejects(List.of(m("OTHER", IMAGE)), true, "unknown type");
        check(mediaForm(i, true).equals("media_type=IMAGE&image_url=https%3A%2F%2Fres.cloudinary.com%2Fdemo%2Fimage%2Fupload%2Fa.jpg&is_carousel_item=true"), "image child form");
        check(mediaForm(v, true).contains("media_type=VIDEO&video_url=") && mediaForm(v, true).endsWith("is_carousel_item=true"), "video child form");
        check(mediaForm(r, true).startsWith("media_type=VIDEO&video_url="), "REEL local normalization");
        check(!mediaForm(v, false).contains("is_carousel_item"), "single item is not child");
        check(mediaSnapshot(List.of(r, i)).equals(r.id() + ":REEL:" + VIDEO + "\n" + i.id() + ":IMAGE:" + IMAGE), "snapshot preserves raw types/order");
        check(!mediaSnapshot(List.of(r, i)).equals(mediaSnapshot(List.of(i, r))), "snapshot order change detected");
        System.out.println("TOTAL " + passed + "/" + passed + " offline media checks; no network");
    }
}
