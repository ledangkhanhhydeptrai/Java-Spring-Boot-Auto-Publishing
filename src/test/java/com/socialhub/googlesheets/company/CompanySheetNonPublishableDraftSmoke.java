package com.socialhub.googlesheets.company;

import java.util.*;

/** Pure regression cases; no DB writes, network requests or mocked receipt creation. */
final class CompanySheetNonPublishableDraftSmoke {
    private static int checks;
    private static void require(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
    }
    private static List<String> draft() {
        var row = new ArrayList<>(Collections.nCopies(25, ""));
        row.set(2, "Nội dung thử nghiệm");
        row.set(5, "Topic");
        row.set(6, "Đăng");
        row.set(10, "Single Photo");
        row.set(15, "https://drive.google.com/file/d/AbCdEfGhIjKlMn/view");
        return row;
    }
    private static final String LINK = "https://www.threads.com/@example/post/AbCdEf";
    private static CompanySheetRows.Row parse(List<String> row) {
        return CompanySheetRows.parse(162,row);
    }
    private static boolean skip(List<String> row) {
        return CompanySheetCompletedDraftRules.skipWithoutPublishing(parse(row).reason());
    }
    private static CompanySheetCompletedDraftRules.Decision receiptReview(
            CompanySheetRows.Row original,List<String> row,boolean unsafe) {
        return CompanySheetCompletedDraftRules.check(162,original.fingerprint(),original.content(),
                row,unsafe,false,false);
    }
    static void run() {
        checks=0;
        for (var reason : CompanySheetRows.Reason.values()) {
            boolean expected = switch(reason) {
                case COMPLETED, EXISTING_LINK, NOT_APPROVED, EXISTING_PUBLISH_TIME -> true;
                default -> false;
            };
            require(CompanySheetCompletedDraftRules.skipWithoutPublishing(reason)==expected,"reason "+reason);
        }
        var row=draft();
        var original=parse(row);
        require(original.reason()==CompanySheetRows.Reason.ELIGIBLE,"eligible original");
        require(!skip(row),"eligible row must proceed to original guard");
        row.set(6,"Hoàn thành"); row.set(11,LINK);
        var before=List.copyOf(row);
        require(skip(row),"completed with link, missing M (Teoxane)");
        require(receiptReview(original,row,false)==CompanySheetCompletedDraftRules.Decision.INVALID_TIME,
                "missing time remains unverified");
        require(row.equals(before),"no change to cells");
        row.set(12,"15/12/2026 16:33:44");
        require(skip(row),"completed with valid time");
        require(receiptReview(original,row,false)==CompanySheetCompletedDraftRules.Decision.SKIP,
                "old completion evidence validation preserved");
        row.set(12,"#REF!");
        require(skip(row),"completed with broken time");
        require(receiptReview(original,row,false)==CompanySheetCompletedDraftRules.Decision.INVALID_TIME,"bad time remains unverified");
        row.set(12,"15/12/2026 16:33:44");
        require(skip(row) && receiptReview(original,row,true)==CompanySheetCompletedDraftRules.Decision.UNSAFE_FORMULA,
                "formula still requires review; not a publish candidate");
        row.set(2,"Nội dung đã thay đổi");
        require(skip(row),"completed with changed identity is still non-publishable");
        require(receiptReview(original,row,false)==CompanySheetCompletedDraftRules.Decision.IDENTITY_CHANGED,
                "identity mismatch is not a verified completion");
        row.set(11,"");
        require(skip(row),"completed with missing link");
        require(receiptReview(original,row,false)==CompanySheetCompletedDraftRules.Decision.INVALID_LINK,
                "missing link remains unverified");
        row=draft(); row.set(11,LINK);
        require(parse(row).reason()==CompanySheetRows.Reason.EXISTING_LINK && skip(row),
                "existing link with stale approval must not publish");
        row=draft(); row.set(12,"15/12/2026 16:33:44");
        require(parse(row).reason()==CompanySheetRows.Reason.EXISTING_PUBLISH_TIME && skip(row),
                "partial receipt must not publish");
        for(String status:List.of("Chờ duyệt","Lỗi đăng tải","")) {
            row=draft(); row.set(6,status);
            require(parse(row).reason()==CompanySheetRows.Reason.NOT_APPROVED && skip(row),"not approved: "+status);
            row.set(6,"Đăng");
            require(!skip(row),"re-approved row re-evaluated");
        }
        row=draft(); row.set(2,"Changed eligible content");
        require(!skip(row) && !original.fingerprint().equals(parse(row).fingerprint()),"changed eligible row must still reach guard");
        row=draft(); row.set(15,"");
        require(parse(row).reason()==CompanySheetRows.Reason.MISSING_MEDIA && !skip(row),"missing media remains a real error");
        row=draft(); row.set(10,"Multiple Photos");
        require(parse(row).reason()==CompanySheetRows.Reason.TYPE_MISMATCH && !skip(row),"type mismatch remains a real error");
        // Local pass selection: a completed row without time, then a waiting
        // row, then a valid eligible row. No status is persisted.
        var completed=draft(); completed.set(6,"Hoàn thành"); completed.set(11,LINK);
        var waiting=draft(); waiting.set(6,"Chờ duyệt");
        var eligible=draft();
        var rows=List.of(completed,waiting,eligible);
        require(rows.stream().filter(r->!skip(r)).findFirst().orElseThrow()==eligible,"next eligible row selected");
        require(rows.get(0).get(12).isEmpty(),"missing time never fabricated");
    }
    public static void main(String[] args) {
        run();
        System.out.println("PASS "+checks+" pure regression checks");
    }
}
