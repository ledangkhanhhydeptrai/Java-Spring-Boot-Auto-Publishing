package com.socialhub.googlesheets.controller;

import java.time.*;
import java.time.format.*;
import java.util.*;
import java.text.Normalizer;

/**
 * Pure validation of a registered Sheet row against an existing approved run job.
 */
final class FanpageStartCheck {
    private FanpageStartCheck() {
    }

    record Media(String source, String publicUrl) {
    }

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    private static String cell(List<String> row, int i) {
        return row != null && row.size() > i && row.get(i) != null ? row.get(i).trim() : "";
    }

    private static String normalized(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replace('đ', 'd').replaceAll("\\s+", " ").trim();
    }

    static boolean header(List<String> row) {
        return normalized(cell(row, 1)).equals("noi dung") && normalized(cell(row, 5)).equals("ngay dang") && normalized(cell(row, 8)).equals("link facebook");
    }

    static boolean dateMatches(String value, OffsetDateTime time) {
        if (time == null) return false;
        var scheduled = time.atZoneSameInstant(VN);
        for (String pattern : List.of("d/M/uuuu H:mm", "d-M-uuuu H:mm", "uuuu-MM-dd H:mm", "d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd")) {
            try {
                var formatter = DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT);
                if (pattern.contains("H"))
                    return LocalDateTime.parse(value, formatter).equals(scheduled.toLocalDateTime().withSecond(0).withNano(0));
                return LocalDate.parse(value, formatter).equals(scheduled.toLocalDate());
            } catch (DateTimeException ignored) {
            }
        }
        return false;
    }

    static boolean matches(List<String> row, String content, OffsetDateTime scheduled, List<Media> refs) {
        return matches(row, content, scheduled, refs, false);
    }

    static boolean matches(List<String> row, String content, OffsetDateTime scheduled, List<Media> refs, boolean verifiedAllocation) {
        if (row == null || content == null || content.isBlank() || !content.equals(cell(row, 1)) || !cell(row, 8).isEmpty() || scheduled == null || (!verifiedAllocation && !dateMatches(cell(row, 5), scheduled)))
            return false;
        List<String> urls = new ArrayList<>();
        for (String raw : List.of(cell(row, 3), cell(row, 4)))
            for (String line : raw.split("\\R")) if (!line.isBlank()) urls.add(line.trim());
        if (urls.size() != refs.size()) return false;
        for (int i = 0; i < urls.size(); i++) {
            var ref = refs.get(i);
            if (ref.publicUrl() == null || ref.publicUrl().isBlank() || (!urls.get(i).equals(ref.source()) && !urls.get(i).equals(ref.publicUrl())))
                return false;
        }
        return true;
    }
}
