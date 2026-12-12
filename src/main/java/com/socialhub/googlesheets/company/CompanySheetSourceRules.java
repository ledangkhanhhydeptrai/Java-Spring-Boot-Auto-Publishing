package com.socialhub.googlesheets.company;

import java.util.regex.Pattern;
import java.util.UUID;

/** Pure validation and canonical source identity; no Google or database calls. */
public final class CompanySheetSourceRules {
    private CompanySheetSourceRules() {}
    private static final Pattern URL = Pattern.compile("^https://docs\\.google\\.com/spreadsheets/(?:u/[0-9]+/)?d/([A-Za-z0-9_-]{20,200})(?:[/\\?#].*)?$");
    private static final Pattern GID = Pattern.compile("[?#&]gid=([0-9]+)(?=[&#]|$)");
    public record Identity(String spreadsheetId, int gid) {
        public String url() {
            return "https://docs.google.com/spreadsheets/d/" + spreadsheetId + "/edit#gid=" + gid;
        }
    }
    public static Identity identity(String raw) {
        if (raw == null || raw.length() > 2048) throw new IllegalArgumentException("URL Google Sheets không hợp lệ");
        var match = URL.matcher(raw.strip());
        if (!match.matches()) throw new IllegalArgumentException("URL Google Sheets không hợp lệ");
        var g = GID.matcher(raw.strip());
        if (!g.find()) throw new IllegalArgumentException("URL phải có gid của tab Brand");
        String gid = g.group(1);
        while (g.find()) if (!gid.equals(g.group(1))) throw new IllegalArgumentException("URL chứa nhiều gid khác nhau");
        int number;
        try { number = Integer.parseInt(gid); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Gid không hợp lệ"); }
        if (number < 0 || !Integer.toString(number).equals(gid)) throw new IllegalArgumentException("Gid không hợp lệ");
        return new Identity(match.group(1), number);
    }
    /** One tab has exactly one destination platform: G/L/M cannot hold two receipts. */
    public static String platform(String raw) {
        if (raw == null) return "THREADS"; // preserve old registry clients
        return switch (raw.strip().toUpperCase(java.util.Locale.ROOT)) {
            case "THREADS" -> "THREADS";
            case "FACEBOOK_PAGE" -> "FACEBOOK_PAGE";
            case "FACEBOOK_GROUP" -> "FACEBOOK_GROUP";
            default -> throw new IllegalArgumentException("Nền tảng không hợp lệ");
        };
    }
    public static UUID groupDestination(String platform, UUID groupId) {
        if ("FACEBOOK_GROUP".equals(platform)) {
            if (groupId == null) throw new IllegalArgumentException("Cần chọn Facebook Group đích cho Sheet");
            return groupId;
        }
        if (groupId != null) throw new IllegalArgumentException("Group ID chỉ dành cho nguồn FACEBOOK_GROUP");
        return null;
    }
    public static String brand(String raw) {
        if (raw == null) throw new IllegalArgumentException("Thiếu tên Brand");
        String name = raw.strip();
        if (name.isEmpty() || name.length() > 120 || name.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Tên Brand phải từ 1 đến 120 ký tự, không chứa ký tự điều khiển");
        return name;
    }
    /** Default to the tail of the platform queue; ties retain the existing created_at/id order. */
    static int automaticPriority(Integer maximum) {
        if (maximum == null || maximum < 100) return 100;
        return maximum == Integer.MAX_VALUE ? maximum : maximum + 1;
    }
    public static int priority(Integer value) {
        if (value == null || value < 0) throw new IllegalArgumentException("Thứ tự ưu tiên phải là số nguyên không âm");
        return value;
    }
    public static boolean enabled(Boolean value) {
        if (value == null) throw new IllegalArgumentException("Thiếu desiredEnabled");
        return value;
    }
}
