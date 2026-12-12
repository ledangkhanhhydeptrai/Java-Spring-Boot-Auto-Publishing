package com.socialhub.googlesheets.company;

import java.time.OffsetDateTime;
import java.util.*;

public final class CompanySheetRecoverySmoke {
    private static int checks;
    private static void check(boolean condition) {
        checks++;
        if (!condition) throw new AssertionError("Recovery check " + checks);
    }
    private static void equal(Object expected, Object actual) {
        check(Objects.equals(expected, actual));
    }
    private static List<String> header() { return new ArrayList<>(CompanySheetRows.HEADER); }
    public static void main(String[] args) {
        checks=0;
        CompanySheetRows.validateHeader(header()); check(true);
        var spaces=header();
        spaces.set(12,"\u00a0THỜI\u00a0GIAN\u202fĐĂNG\u00a0");
        CompanySheetRows.validateHeader(spaces); check(true);
        var wrong=header(); wrong.set(12,"Ngày tạo");
        try { CompanySheetRows.validateHeader(wrong); throw new AssertionError("Bad header accepted"); }
        catch (IllegalArgumentException e) {
            equal("HEADER_MISMATCH_M",CompanySheetDiagnostics.headerCode(e.getMessage()));
            equal("HEADER_MISMATCH_M",CompanySheetDiagnostics.scanFailure("PREVIEW",400,e.getMessage()));
        }
        equal(null,CompanySheetDiagnostics.headerCode("Sai header cột N; cần #REF!"));
        equal(null,CompanySheetDiagnostics.headerCode(null));
        equal("PREVIEW_BAD_REQUEST",CompanySheetDiagnostics.scanFailure("PREVIEW",400,"range rejected"));
        equal("RETRY_SCAN",CompanySheetDiagnostics.scanFailure("PREVIEW",503,"temporary"));
        equal("RETRY_SCAN",CompanySheetDiagnostics.scanFailure("CONFIRM_DRAFT",400,"other"));
        equal("WAIT_HEADER_MISMATCH_M",CompanySheetDiagnostics.dispatchWait("HEADER_MISMATCH_M",6,false));
        equal("WAIT_PREVIEW_BAD_REQUEST",CompanySheetDiagnostics.dispatchWait("PREVIEW_BAD_REQUEST",1,false));
        equal("WAIT_DISCOVERY_ERROR",CompanySheetDiagnostics.dispatchWait("RETRY_SCAN",6,false));
        equal("WAIT_SCAN_LIMIT",CompanySheetDiagnostics.dispatchWait("SCAN_LIMIT",0,true));
        equal("WAIT_SCAN",CompanySheetDiagnostics.dispatchWait("WAIT_SCAN",0,false));
        equal("AUTH_REQUIRED",CompanySheetDiagnostics.dispatchWait("AUTH_REQUIRED",1,false));
        equal(900,CompanySheetDiscoveryRules.errorDelay(6));
        equal(10002,CompanySheetDiscoveryRules.afterPage(10002).nextRow());
        var row=new ArrayList<>(Collections.nCopies(25,""));
        row.set(2,"Approved content"); row.set(6,"Đăng"); row.set(10,"VIDEO");
        row.set(14,"https://res.cloudinary.com/demo/video/upload/test.mp4");
        var parsed=CompanySheetRows.parse(10002,row);
        equal(CompanySheetRows.Reason.ELIGIBLE,parsed.reason());
        var at=OffsetDateTime.parse("2026-12-11T22:06:10+07:00");
        String url="https://www.threads.com/@example/post/AbCdEf";
        check(CompanySheetReceiptRules.validReceipt("123456",url,at));
        var plan=CompanySheetReceiptRules.plan(10002,parsed.fingerprint(),row,"123456",url,at);
        equal(CompanySheetReceiptRules.State.READY,plan.state());
        equal("Hoàn thành",plan.proposedCells().get("G10002"));
        equal(url,plan.proposedCells().get("L10002"));
        equal("11/12/2026 22:06:10",plan.proposedCells().get("M10002"));
        row.set(6,"Hoàn thành"); row.set(11,url); row.set(12,"11/12/2026 22:06:10");
        equal(CompanySheetReceiptRules.State.ALREADY_WRITTEN,
            CompanySheetReceiptRules.plan(10002,parsed.fingerprint(),row,"123456",url,at).state());
        row.set(11,"https://www.threads.com/@example/post/Different");
        equal(CompanySheetReceiptRules.State.REVIEW_SOURCE,
            CompanySheetReceiptRules.plan(10002,parsed.fingerprint(),row,"123456",url,at).state());
        row.set(11,url); row.set(2,"Changed content");
        equal(CompanySheetReceiptRules.State.REVIEW_SOURCE,
            CompanySheetReceiptRules.plan(10002,parsed.fingerprint(),row,"123456",url,at).state());
        equal(CompanySheetReceiptRules.State.REVIEW_RECEIPT,
            CompanySheetReceiptRules.plan(10002,parsed.fingerprint(),row,"123456","https://example.org/post",at).state());
        System.out.println("V243 RECOVERY SMOKE PASS: " + checks);
    }
}
