package com.socialhub.googlesheets.company;

public final class CompanySheetSourceRulesSmoke {
    private static int passed;
    private static final String ID = "ExampleSpreadsheetId1234567890";
    private static final String BASE = "https://docs.google.com/spreadsheets/d/" + ID;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("check " + (passed+1)); passed++; }
    private static void rejects(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException e) { passed++; return; }
        throw new AssertionError("expected rejection at " + (passed+1));
    }
    public static void runAll() {
        passed = 0;
        check(CompanySheetSourceRules.platform(null).equals("THREADS"));
        check(CompanySheetSourceRules.platform("THREADS").equals("THREADS"));
        check(CompanySheetSourceRules.platform(" facebook_page ").equals("FACEBOOK_PAGE"));
        check(CompanySheetSourceRules.platform("threads").equals("THREADS"));
        rejects(() -> CompanySheetSourceRules.platform(""));
        check(CompanySheetSourceRules.platform("FACEBOOK_GROUP").equals("FACEBOOK_GROUP"));
        check(CompanySheetSourceRules.platform(" facebook_group ").equals("FACEBOOK_GROUP"));
        var group=java.util.UUID.randomUUID();
        check(CompanySheetSourceRules.groupDestination("FACEBOOK_GROUP",group).equals(group));
        check(CompanySheetSourceRules.groupDestination("THREADS",null)==null);
        check(CompanySheetSourceRules.groupDestination("FACEBOOK_PAGE",null)==null);
        rejects(() -> CompanySheetSourceRules.groupDestination("FACEBOOK_GROUP",null));
        rejects(() -> CompanySheetSourceRules.groupDestination("THREADS",group));
        rejects(() -> CompanySheetSourceRules.groupDestination("FACEBOOK_PAGE",group));
        rejects(() -> CompanySheetSourceRules.platform("FACEBOOK_PAGE,THREADS"));
        rejects(() -> CompanySheetSourceRules.platform("INSTAGRAM"));
        var zero = CompanySheetSourceRules.identity(BASE + "/edit#gid=0");
        check(zero.gid() == 0);
        check(zero.spreadsheetId().equals(ID));
        check(zero.url().equals(BASE + "/edit#gid=0"));
        check(zero.equals(CompanySheetSourceRules.identity(BASE + "/edit?usp=sharing&gid=0#gid=0")));
        check(!zero.equals(CompanySheetSourceRules.identity(BASE + "/edit#gid=15")));
        check(!zero.equals(CompanySheetSourceRules.identity(BASE + "ABC/edit#gid=0")));
        check(zero.equals(CompanySheetSourceRules.identity("https://docs.google.com/spreadsheets/u/1/d/" + ID + "/edit#gid=0")));
        rejects(() -> CompanySheetSourceRules.identity(BASE + "/edit"));
        rejects(() -> CompanySheetSourceRules.identity(BASE + "/edit?gid=1#gid=2"));
        rejects(() -> CompanySheetSourceRules.identity(BASE + "/edit#gid=00"));
        rejects(() -> CompanySheetSourceRules.identity(BASE + "/edit#gid=2147483648"));
        rejects(() -> CompanySheetSourceRules.identity(BASE + "/edit#gid=-1"));
        rejects(() -> CompanySheetSourceRules.identity("https://docs.google.com.evil.example/spreadsheets/d/" + ID + "/edit#gid=0"));
        rejects(() -> CompanySheetSourceRules.identity(null));
        check(CompanySheetSourceRules.brand("  Thương hiệu A  ").equals("Thương hiệu A"));
        rejects(() -> CompanySheetSourceRules.brand(" "));
        rejects(() -> CompanySheetSourceRules.brand("A".repeat(121)));
        rejects(() -> CompanySheetSourceRules.brand("A\nB"));
        check(CompanySheetSourceRules.priority(0) == 0);
        rejects(() -> CompanySheetSourceRules.priority(-1));
        rejects(() -> CompanySheetSourceRules.priority(null));
        check(CompanySheetSourceRules.enabled(true));
        check(!CompanySheetSourceRules.enabled(false));
        rejects(() -> CompanySheetSourceRules.enabled(null));
    }
    public static void main(String[] args) { runAll(); System.out.println("PASS: " + passed + " source rules checks"); }
}
