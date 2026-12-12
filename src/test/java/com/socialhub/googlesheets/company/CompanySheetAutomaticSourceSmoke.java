package com.socialhub.googlesheets.company;

/** JDK-only smoke checks, also called by the JUnit wrapper. */
public final class CompanySheetAutomaticSourceSmoke {
    private static int count;
    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        count++;
    }
    private static void rejects(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { count++; return; }
        throw new AssertionError("Expected validation failure");
    }
    public static void run() {
        count = 0;
        equal(100, CompanySheetSourceRules.automaticPriority(null));
        equal(100, CompanySheetSourceRules.automaticPriority(1));
        equal(100, CompanySheetSourceRules.automaticPriority(99));
        equal(101, CompanySheetSourceRules.automaticPriority(100));
        equal(151, CompanySheetSourceRules.automaticPriority(150));
        equal(Integer.MAX_VALUE, CompanySheetSourceRules.automaticPriority(Integer.MAX_VALUE - 1));
        equal(Integer.MAX_VALUE, CompanySheetSourceRules.automaticPriority(Integer.MAX_VALUE));
        equal("TRANG", CompanySheetSourceRules.brand(" TRANG "));
        rejects(() -> CompanySheetSourceRules.brand(""));
        rejects(() -> CompanySheetSourceRules.brand("X".repeat(121)));
        rejects(() -> CompanySheetSourceRules.brand("X\nY"));
        String base = "https://docs.google.com/spreadsheets/d/abcdefghijklmnopqrstuvwxyz0123456789/edit";
        equal(base + "#gid=7", CompanySheetSourceRules.identity(base + "?gid=7#gid=7").url());
        rejects(() -> CompanySheetSourceRules.identity(base));
        rejects(() -> CompanySheetSourceRules.identity(base + "?gid=7#gid=8"));
        rejects(() -> CompanySheetSourceRules.groupDestination("FACEBOOK_GROUP", null));
        equal(null, CompanySheetSourceRules.groupDestination("THREADS", null));
        rejects(() -> CompanySheetSourceRules.groupDestination("THREADS", java.util.UUID.randomUUID()));
        equal("THREADS", CompanySheetSourceRules.platform(null)); // old API compatibility
        rejects(() -> CompanySheetSourceRules.platform("unknown"));
        System.out.println("Automatic source rules: " + count + " checks PASS");
    }
    public static void main(String[] args) { run(); }
}
