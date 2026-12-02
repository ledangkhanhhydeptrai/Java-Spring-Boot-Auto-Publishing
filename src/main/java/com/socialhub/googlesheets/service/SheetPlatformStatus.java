package com.socialhub.googlesheets.service;

import java.net.URI;
import java.util.Locale;
import java.text.Normalizer;

/** G is shared display status; H/I are separate platform evidence. */
public final class SheetPlatformStatus {
    private SheetPlatformStatus() {}
    private static String clean(String s) { return s == null ? "" : s.trim(); }
    private static String norm(String s) {
        return Normalizer.normalize(clean(s), Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .replace('đ','d').replace('Đ','D').toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
    private static boolean link(String raw, String... hosts) {
        try {
            URI u=URI.create(clean(raw));
            if (!"https".equalsIgnoreCase(u.getScheme()) || u.getUserInfo()!=null || u.getPort()!=-1
                    || u.getHost()==null || u.getPath()==null || u.getPath().length()<2) return false;
            for (String h:hosts) if (h.equalsIgnoreCase(u.getHost())) return true;
        } catch (IllegalArgumentException ignored) {}
        return false;
    }
    public static boolean threadsLink(String h) { return link(h,"www.threads.com","www.threads.net","threads.com","threads.net"); }
    /** A completed Fanpage row may contain multiple newline-separated verified URLs.
     * Recognition only: this does not prove publication or authorize dispatch.
     * The existing single-link format remains valid; reject incomplete/malformed lists. */
    public static boolean facebookLink(String i) {
        String value=clean(i);
        if (value.isEmpty() || value.length()>50000) return false;
        java.util.Set<String> seen=new java.util.HashSet<>();
        for (String raw:value.split("\\R",-1)) {
            String url=clean(raw);
            if (url.isEmpty() || !link(url,"www.facebook.com","facebook.com") || !seen.add(url)) return false;
        }
        return true;
    }
    public static boolean fanpageEligible(String g,String h,String i,String l) {
        String status=norm(g);
        if (!clean(i).isEmpty() || !clean(l).isEmpty() || (!clean(h).isEmpty() && !threadsLink(h))) return false;
        return "chua dang".equals(status) || ("da dang".equals(status) && threadsLink(h));
    }
    public static boolean threadsEligible(String g,String h,String i) {
        if (!clean(h).isEmpty() || (!clean(i).isEmpty() && !facebookLink(i))) return false;
        return "chua dang".equals(norm(g)) || ("da dang".equals(norm(g)) && facebookLink(i));
    }
    /** Preserve the existing B:H fingerprint for a standard G transition caused by Facebook I.
     * Never ignore arbitrary status changes or changes to content, media, date or H. */
    public static String threadsHashStatus(String g,String h,String i) {
        return "Đã đăng".equals(g) && clean(h).isEmpty() && facebookLink(i) ? "Chưa đăng" : g;
    }
    /** Only mark a standard unpublished status when a DB-confirmed link matches the resulting cell. */
    public static String confirmedStatus(String g,boolean verified) {
        return verified && "Chưa đăng".equals(g) ? "Đã đăng" : g;
    }
}
