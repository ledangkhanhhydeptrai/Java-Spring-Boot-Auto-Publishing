package com.socialhub.threads;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.List;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsImageDeliveryTest {
    private static final String BASE = "https://res.cloudinary.com/test/image/upload/";
    private static final String ASSET = "v123/socialhub/posts/drive_v2_" + "a".repeat(64) + ".jpg";
    private static final String ORIGINAL = BASE + ASSET;
    private static final String BOUNDED = BASE + "c_limit,w_2048,h_2048,q_80,f_jpg/" + ASSET;

    @Test void boundsCachedDriveImageRegardlessOfFileSizeAndPreservesSnapshot() {
        var item = new ThreadsPublishingService.MediaItem(UUID.randomUUID(), ORIGINAL, "IMAGE");
        String snapshot = ThreadsPublishingService.mediaSnapshot(List.of(item));
        String expected = "media_type=IMAGE&image_url=" + URLEncoder.encode(BOUNDED, StandardCharsets.UTF_8);
        assertEquals(expected, ThreadsPublishingService.containerMediaForm(item, false, true));
        assertEquals(expected + "&is_carousel_item=true", ThreadsPublishingService.containerMediaForm(item, true, true));
        assertEquals(snapshot, ThreadsPublishingService.mediaSnapshot(List.of(item)));
        assertEquals(ORIGINAL, item.publicUrl());
        assertEquals(ThreadsPublishingService.mediaForm(item, false), ThreadsPublishingService.containerMediaForm(item, false, false));
    }

    @Test void leavesOtherUrlsAndVideoUnchanged() {
        assertEquals(BOUNDED, CompanyThreadsImageDelivery.boundedUrl(BOUNDED));
        assertEquals(ORIGINAL + "?token=x", CompanyThreadsImageDelivery.boundedUrl(ORIGINAL + "?token=x"));
        assertEquals(BASE + "other.jpg", CompanyThreadsImageDelivery.boundedUrl(BASE + "other.jpg"));
        String video = "https://res.cloudinary.com/test/video/upload/v123/video.mp4";
        var item = new ThreadsPublishingService.MediaItem(UUID.randomUUID(), video, "VIDEO");
        assertEquals(ThreadsPublishingService.mediaForm(item, true), ThreadsPublishingService.containerMediaForm(item, true, true));
    }
}
