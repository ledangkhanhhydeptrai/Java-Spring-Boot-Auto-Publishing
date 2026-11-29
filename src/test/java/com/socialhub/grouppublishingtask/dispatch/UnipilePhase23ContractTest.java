package com.socialhub.grouppublishingtask.dispatch;

import java.util.List;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Offline checks only; no API calls and no database writes.
 */
public class UnipilePhase23ContractTest {
    static int count;

    static void check(boolean pass) {
        if (!pass) throw new AssertionError("check " + (count + 1));
        count++;
    }

    static void reject(Runnable r) {
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            count++;
            return;
        }
        throw new AssertionError("Expected rejection");
    }

    static UnipilePilotPayload.Candidate candidate(List<UnipilePilotPayload.MediaRef> refs, boolean approved, String text) {
        return new UnipilePilotPayload.Candidate(UUID.randomUUID(), "123", text, "PENDING", true, approved, refs, UnipilePilotPayload.snapshot(text, refs));
    }

    public static void main(String[] args) throws Exception {
        var a = new UnipilePilotPayload.MediaRef("IMAGE", "https://res.cloudinary.com/test/image/upload/v1/a.jpg");
        var b = new UnipilePilotPayload.MediaRef("IMAGE", "https://res.cloudinary.com/test/image/upload/v1/b.png");
        var v = new UnipilePilotPayload.MediaRef("VIDEO", "https://res.cloudinary.com/test/video/upload/v1/c.mp4");
        var bad = new UnipilePilotPayload.MediaRef("IMAGE", "https://evil.example/a.jpg");
        var both = List.of(a, b);
        check(candidate(both, true, "caption").eligibleMedia());
        check(candidate(List.of(a), true, "caption").eligibleMedia());
        check(candidate(List.of(v), true, "caption").eligibleMedia());
        check(candidate(List.of(), true, "caption").eligibleText());
        check(!candidate(both, false, "caption").eligibleMedia());
        check(candidate(both, false, "caption").diagnosis().equals("NOT_APPROVED_OR_POST_STATUS"));
        check(candidate(List.of(a, b, a), true, "caption").diagnosis().equals("TOO_MANY_MEDIA"));
        check(candidate(List.of(a, v), true, "caption").diagnosis().equals("MIXED_OR_MULTIPLE_VIDEO"));
        check(candidate(List.of(v, v), true, "caption").diagnosis().equals("MIXED_OR_MULTIPLE_VIDEO"));
        check(candidate(List.of(a, bad), true, "caption").diagnosis().equals("INVALID_MEDIA_URL"));
        check(candidate(List.of(a, new UnipilePilotPayload.MediaRef("IMAGE", null)), true, "caption").diagnosis().equals("INVALID_MEDIA_URL"));
        check(candidate(List.of(), true, "").diagnosis().equals("EMPTY_CONTENT"));
        check(!UnipilePilotPayload.snapshot("x", both).equals(UnipilePilotPayload.snapshot("x", List.of(b, a))));
        check(!UnipilePilotPayload.snapshot("x", both).equals(UnipilePilotPayload.snapshot("x", List.of(a, a))));
        check(!UnipilePilotPayload.snapshot("x", both).equals(UnipilePilotPayload.snapshot("y", both)));
        check(UnipilePilotPayload.snapshot("x", List.of(a)).equals(UnipilePilotPayload.snapshot("x", 1, a.type(), a.url())));
        check(UnipilePilotPayload.snapshot("x", List.of()).equals(UnipilePilotPayload.hash("x")));
        byte[] jpg = {(byte) 255, (byte) 216, (byte) 255, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        byte[] png = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 3, 4, 5, 6};
        byte[] mp4 = {0, 0, 0, 12, 'f', 't', 'y', 'p', 0, 0, 0, 0};
        var first = UnipileMediaResolver.encode("IMAGE", "image/jpeg", jpg);
        var second = UnipileMediaResolver.encode("IMAGE", "image/png", png);
        var video = UnipileMediaResolver.encode("VIDEO", "video/mp4", mp4);
        var publisher = UnipilePilotClient.multipartAll("Kiểm thử", List.of(first, second), "two-images");
        var wire = UnipilePhase22ContractTest.collect(publisher);
        var expected = new java.io.ByteArrayOutputStream();
        expected.writeBytes(("--two-images\r\nContent-Disposition: form-data; name=\"text\"\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nKiểm thử\r\n--two-images\r\nContent-Disposition: form-data; name=\"attachments[0]\"; filename=\"image.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        expected.writeBytes(jpg);
        expected.writeBytes(("\r\n--two-images\r\nContent-Disposition: form-data; name=\"attachments[1]\"; filename=\"image.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        expected.writeBytes(png);
        expected.writeBytes("\r\n--two-images--\r\n".getBytes(StandardCharsets.UTF_8));
        check(Arrays.equals(wire, expected.toByteArray()));
        check(publisher.contentLength() == wire.length);
        reject(() -> UnipilePilotClient.multipartAll("x", List.of(first, video), "safe"));
        reject(() -> UnipilePilotClient.multipartAll("x", List.of(first, second, first), "safe"));
        reject(() -> UnipilePilotClient.multipartAll("x", List.of(first, second), "bad\r\n"));
        byte[] large = new byte[9 * 1024 * 1024];
        System.arraycopy(jpg, 0, large, 0, jpg.length);
        var big = UnipileMediaResolver.encode("IMAGE", "image/jpeg", large);
        reject(() -> UnipilePilotClient.validateMedia(List.of(big, big)));
        System.out.println("PASS: " + count + " Phase 2.3 offline contract checks");
    }
}
