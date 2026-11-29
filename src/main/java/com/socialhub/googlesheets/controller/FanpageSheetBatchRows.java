package com.socialhub.googlesheets.controller;

import com.socialhub.excelimport.service.implement.ExcelMediaList;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.regex.Pattern;
import java.text.Normalizer;

/**
 * Pure selection for the whole Sheet. No I/O, no publishing, no rewriting source status.
 */
public final class FanpageSheetBatchRows {
    private FanpageSheetBatchRows() {
    }

    public record Page(UUID id, String name) {
    }

    public record Row(int number, List<String> cells) {
    }

    public record Rejected(int row, String reason) {
    }

    public record Selection(Map<UUID, List<Row>> groups, List<Rejected> rejected, int total) {
    }

    private static final Pattern NAME = Pattern.compile("^\\[([^\\]]{2,100})\\]");

    public static String cell(List<String> cells, int index) {
        return cells != null && cells.size() > index && cells.get(index) != null ? cells.get(index).trim() : "";
    }

    public static String norm(String s) {
        return Normalizer.normalize(s == null ? "" : s.trim(), Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .replace('đ', 'd').replace('Đ', 'D').toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    static String topic(String value) {
        var matcher = NAME.matcher(value.trim());
        return value.startsWith("[") ? (matcher.find() ? norm(matcher.group(1)) : "") : norm(value);
    }

    public static boolean header(List<String> c) {
        String first = norm(cell(c, 0));
        if (!first.isEmpty() && !"stt".equals(first)) return false;
        String[] expected = {"noi dung", "topic", "anh 1", "anh 2", "ngay dang", "trang thai", "link bai da dang", "link facebook"};
        for (int i = 0; i < expected.length; i++) if (!expected[i].equals(norm(cell(c, i + 1)))) return false;
        return true;
    }

    static boolean dateValid(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }

        for (String format : List.of(
                "dd-MM-uuuu",
                "d-M-uuuu",
                "d/M/uuuu",
                "uuuu-MM-dd"
        )) {
            try {
                LocalDate.parse(
                        value.trim(),
                        DateTimeFormatter.ofPattern(format)
                                .withResolverStyle(ResolverStyle.STRICT)
                );
                return true;
            } catch (java.time.DateTimeException ignored) {
            }
        }

        return false;
    }

    public static Selection select(List<Row> all, List<Page> pages, Set<String> existing) {
        Map<String, List<UUID>> names = new HashMap<>();
        for (Page p : pages) names.computeIfAbsent(norm(p.name()), x -> new ArrayList<>()).add(p.id());
        Map<String, Integer> count = new HashMap<>();
        for (Row r : all) {
            String content = cell(r.cells(), 1);
            if (!content.isEmpty()) count.merge(content, 1, Integer::sum);
        }
        Map<UUID, List<Row>> groups = new LinkedHashMap<>();
        List<Rejected> rejected = new ArrayList<>();
        for (Row r : all) {
            var c = r.cells();
            String content = cell(c, 1), reason = null;
            var matches = names.getOrDefault(topic(cell(c, 2)), List.of());
            if (content.isEmpty()) reason = "Thiếu nội dung";
            else if (!"chua dang".equals(norm(cell(c, 6))) || !cell(c, 7).isEmpty() || !cell(c, 8).isEmpty() || !cell(c, 11).isEmpty())
                reason = "Đã đăng hoặc chưa rõ lịch sử";
            else if (count.getOrDefault(content, 0) != 1 || existing.contains(content))
                reason = "Nội dung đã tồn tại hoặc trùng nguồn";
            else if (matches.size() != 1) reason = "Topic không khớp duy nhất một Fanpage CONNECTED";
            else if (!dateValid(cell(c, 5))) reason = "Ngày F không hợp lệ";
            if (reason == null) {
                try {
                    ExcelMediaList.parse(cell(c, 3), cell(c, 4), "");
                } catch (IllegalArgumentException ex) {
                    reason = "Ảnh D/E không hợp lệ: " + ex.getMessage();
                }
            }
            if (reason != null) rejected.add(new Rejected(r.number(), reason));
            else groups.computeIfAbsent(matches.getFirst(), x -> new ArrayList<>()).add(r);
        }
        Map<UUID, List<Row>> immutable = new LinkedHashMap<>();
        groups.forEach((k, v) -> immutable.put(k, List.copyOf(v)));
        return new Selection(Collections.unmodifiableMap(immutable), List.copyOf(rejected), all.size());
    }
}
