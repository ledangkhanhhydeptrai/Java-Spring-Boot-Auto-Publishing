package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveMediaPlan;

import java.text.Normalizer;
import java.util.*;

/** Read-only company A:Y contract. Eligibility is structural, not permission to publish. */
public final class CompanySheetRows {
    private CompanySheetRows() {}
    public static final int COLUMN_COUNT = 25;
    public static final List<String> HEADER = List.of("STT", "Chủ đề", "Nội dung chính",
            "Cuối bài đăng | CTA (Bắt buộc)", "Gộp link media", "Topic", "Duyệt Đăng",
            "ID_check", "Page_ID", "Account_key", "Loại bài viết", "Link bài viết",
            "Thời gian đăng", "#REF!", "Link video", "Ảnh 1 (đại diện)", "Ảnh 2", "Ảnh 3",
            "Ảnh 4", "Ảnh 5", "Ảnh 6", "Ảnh 7", "Ảnh 8", "Ảnh 9", "Ảnh 10");

    public enum Reason { ELIGIBLE, EMPTY, COMPLETED, EXISTING_LINK, NOT_APPROVED,
        EXISTING_PUBLISH_TIME, MISSING_CONTENT, MISSING_MEDIA, INVALID_MEDIA, TYPE_MISMATCH }
    public record Media(String column, String sourceUrl, String expectedType) {}
    public record Row(int rowNumber, Reason reason, String content, String topic, String mediaType,
                      List<Media> media, String sourceStatus, boolean ctaPresent,
                      boolean aggregateMediaPresent, String fingerprint, String message, String subject) {
        // Keep source compatibility for existing tests and callers.
        public Row(int rowNumber, Reason reason, String content, String topic, String mediaType,
                   List<Media> media, String sourceStatus, boolean ctaPresent,
                   boolean aggregateMediaPresent, String fingerprint, String message) {
            this(rowNumber, reason, content, topic, mediaType, media, sourceStatus,
                    ctaPresent, aggregateMediaPresent, fingerprint, message, "");
        }
    }

    private static String cell(List<String> cells, int i) {
        return i < cells.size() ? Objects.toString(cells.get(i), "").strip() : "";
    }
    private static String normalized(String value) {
        return Normalizer.normalize(value.strip(), Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
    private static String normalizedHeader(String value) {
        // Unicode spaces from copied spreadsheet labels are formatting, not schema changes.
        return Normalizer.normalize(value, Normalizer.Form.NFC)
                .replaceAll("(?U)\\s+", " ").strip().toLowerCase(Locale.ROOT);
    }
    public static void validateHeader(List<String> cells) {
        Objects.requireNonNull(cells, "header");
        for (int i = 0; i < COLUMN_COUNT; i++) {
            if (i == 13) continue; // N is intentionally unused, including #REF!.
            if (!normalizedHeader(HEADER.get(i)).equals(normalizedHeader(cell(cells, i))))
                throw new IllegalArgumentException("Sai header cột " + (char) ('A' + i)
                        + "; cần " + HEADER.get(i));
        }
    }
    public static Row parse(int number, List<String> cells) {
        return parse(number,cells,false);
    }
    public static Row parse(int number, List<String> cells, boolean allowMixedThreads) {
        if (number < 2) throw new IllegalArgumentException("Data row must start at 2");
        Objects.requireNonNull(cells, "cells");
        String main = cell(cells, 2), cta = cell(cells, 3), topic = cell(cells, 5), subject = cell(cells, 1);
        String content = cta.isBlank() ? main : main.isBlank() ? cta : main + "\n\n" + cta;
        String status = cell(cells, 6), type = normalized(cell(cells, 10));
        boolean aggregate = !cell(cells, 4).isBlank();
        boolean structured = false;
        for (int i = 14; i < COLUMN_COUNT; i++) structured |= !cell(cells, i).isBlank();
        if (main.isBlank() && cta.isBlank() && !aggregate && !structured && status.isBlank()
                && cell(cells, 11).isBlank() && cell(cells, 12).isBlank())
            return rejected(number, Reason.EMPTY, content, topic, subject, status, cta, aggregate, "Dòng trống");
        var approval = CompanySheetApprovalRules.status(status);
        if (approval == CompanySheetApprovalRules.Status.COMPLETED)
            return rejected(number, Reason.COMPLETED, content, topic, subject, status, cta, aggregate, "Đã hoàn thành");
        if (!cell(cells, 11).isBlank())
            return rejected(number, Reason.EXISTING_LINK, content, topic, subject, status, cta, aggregate, "Đã có kết quả ở L");
        if (approval != CompanySheetApprovalRules.Status.APPROVED)
            return rejected(number, Reason.NOT_APPROVED, content, topic, subject, status, cta, aggregate,
                    switch (approval) {
                        case WAITING -> "G đang Chờ duyệt";
                        case FAILED -> "G báo Lỗi đăng tải; cần đối soát trước khi duyệt lại";
                        default -> "G chưa được duyệt Đăng";
                    });
        if (!cell(cells, 12).isBlank())
            return rejected(number, Reason.EXISTING_PUBLISH_TIME, content, topic, subject, status, cta, aggregate, "M có thời gian nhưng thiếu link; cần đối soát");
        // The Threads Company Sheet mode permits media-only posts. Text and other
        // platforms still require column C; O:Y must pass all media checks below.
        if (main.isBlank() && (!allowMixedThreads || !structured || type.equals("text")))
            return rejected(number, Reason.MISSING_CONTENT, content, topic, subject, status, cta, aggregate, "Thiếu nội dung chính ở C");
        // Only an explicit Text row may have no media. Reject stale media instead
        // of silently publishing text and dropping the company's attachments.
        if (type.equals("text")) {
            if (structured || aggregate)
                return rejected(number, Reason.TYPE_MISMATCH, content, topic, subject, status, cta, aggregate,
                        "Loại Text không được có media ở E hoặc O:Y");
            return eligible(number, main, cta, topic, subject, content, status, aggregate, "TEXT", List.of());
        }
        if (!structured)
            return rejected(number, Reason.MISSING_MEDIA, content, topic, subject, status, cta, aggregate,
                    aggregate ? "Chỉ có E; chưa xác định được media từ O:Y" : "Thiếu ảnh/video ở O:Y");
        List<Media> media = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        try {
            for (int i = 14; i < COLUMN_COUNT; i++) {
                String url = cell(cells, i);
                if (url.isBlank()) continue;
                String expected = i == 14 ? "VIDEO" : "IMAGE";
                // One URL per structured cell, as defined by the company template.
                if (url.lines().count() != 1) throw new IllegalArgumentException("One URL per cell");
                var source = DriveMediaPlan.parse(url);
                if (source.type() != null && !expected.equals(source.type()))
                    throw new IllegalArgumentException("Wrong direct media type");
                String key = source.id() == null ? "url:" + source.url() : "drive:" + source.id();
                if (!unique.add(key)) throw new IllegalArgumentException("Duplicate media");
                media.add(new Media(String.valueOf((char) ('A' + i)), url, expected));
            }
        } catch (IllegalArgumentException ex) {
            return rejected(number, Reason.INVALID_MEDIA, content, topic, subject, status, cta, aggregate,
                    "URL không hợp lệ, sai cột hoặc trùng media ở O:Y");
        }
        long videos = media.stream().filter(m -> m.expectedType().equals("VIDEO")).count();
        // Keep the legacy pair (O then P) byte-for-byte stable for existing fingerprints.
        // Only the explicit new K label changes ordering and permits 2-10 images.
        boolean multiplePhotosVideo = type.equals("multiple photos + video");
        boolean mixed = allowMixedThreads && videos == 1 &&
                (multiplePhotosVideo ? media.size() >= 3 : media.size() == 2);
        if (mixed && multiplePhotosVideo) {
            // The parser collects O first, then P:Y. Move only O to the end.
            media.add(media.removeFirst());
        }
        String actual = mixed ? "MIXED_CAROUSEL" : videos == 1 ? "VIDEO" : media.size() == 1 ? "IMAGE" : "CAROUSEL";
        boolean match = mixed || videos == 0 || media.size() == 1;
        match &= switch (type) {
            case "" -> true;
            case "video" -> mixed || actual.equals("VIDEO");
            case "reel", "reels" -> mixed || actual.equals("VIDEO");
            case "single photo", "image", "photo", "ảnh" -> actual.equals("IMAGE");
            case "multi photo", "multiple photos", "multiple photo", "carousel", "nhiều ảnh" -> mixed || actual.equals("CAROUSEL");
            case "mixed", "video + image", "video + ảnh", "video + photo", "single photo + video" -> mixed;
            case "multiple photos + video" -> mixed;
            default -> false;
        };
        if (!match) return rejected(number, Reason.TYPE_MISMATCH, content, topic, subject, status, cta, aggregate,
                allowMixedThreads ? "Loại K không khớp; Threads: Multiple Photos + Video cần 2–10 ảnh và 1 video; các loại hỗn hợp cũ cần đúng 1 ảnh và 1 video" : "Loại bài viết K không khớp media; không trộn video với ảnh");
        if (!mixed && (type.equals("reel") || type.equals("reels"))) actual = "REEL";
        return eligible(number, main, cta, topic, subject, content, status, aggregate, actual, media);
    }
    private static Row eligible(int number, String main, String cta, String topic, String subject, String content,
                                String status, boolean aggregate, String actual, List<Media> media) {
        // Fingerprint content and ordered media only. Status and result cells are not content identity.
        StringBuilder raw = new StringBuilder();
        append(raw, main); append(raw, cta); append(raw, topic); append(raw, actual);
        for (Media m : media) { append(raw, m.column()); append(raw, m.sourceUrl()); append(raw, m.expectedType()); }
        return new Row(number, Reason.ELIGIBLE, content, topic, actual, List.copyOf(media), status,
                !cta.isBlank(), aggregate, DriveMediaPlan.sha256(raw.toString()),
                "Đạt kiểm tra cấu trúc; chưa xác minh quyền Drive, MIME, giới hạn provider hoặc tạo job", subject);
    }
    private static void append(StringBuilder b, String v) { b.append(v.length()).append(':').append(v); }
    private static Row rejected(int number, Reason reason, String content, String topic, String subject, String status,
                                String cta, boolean aggregate, String message) {
        return new Row(number, reason, content, topic, null, List.of(), status, !cta.isBlank(), aggregate, null, message, subject);
    }
}
