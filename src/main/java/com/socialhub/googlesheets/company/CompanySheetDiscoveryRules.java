package com.socialhub.googlesheets.company;

/** Pure decisions for bounded recurring discovery. */
public final class CompanySheetDiscoveryRules {
    private CompanySheetDiscoveryRules() {}
    public static final int FIRST_ROW=2;
    public record Cursor(int nextRow, boolean cycleComplete, int delaySeconds) {}
    public static Cursor afterPage(Integer nextRow) {
        if(nextRow==null) return new Cursor(FIRST_ROW,true,120);
        if(nextRow<FIRST_ROW) throw new IllegalArgumentException("Invalid next row");
        return new Cursor(nextRow,false,10);
    }
    /** Entire approval-column snapshot, including sparse rows. Never infer end from an empty page. */
    static Integer nextApprovedRow(java.util.List<java.util.List<String>> rows,int start) {
        if(start<FIRST_ROW || rows.isEmpty() || rows.getFirst().isEmpty()
                || !java.text.Normalizer.normalize(rows.getFirst().getFirst(),java.text.Normalizer.Form.NFC)
                    .replaceAll("(?U)\\s+"," ").strip().equalsIgnoreCase("Duyệt Đăng"))
            throw new IllegalArgumentException("Approval snapshot invalid");
        for(int i=start-1;i<rows.size();i++) {
            var cells=rows.get(i);
            if(!cells.isEmpty() && CompanySheetApprovalRules.status(cells.getFirst())==CompanySheetApprovalRules.Status.APPROVED) return i+1;
        }
        return null;
    }
    public static int errorDelay(int consecutiveErrors) {
        if(consecutiveErrors<1) throw new IllegalArgumentException("Invalid error count");
        return Math.min(900, 30*(1 << Math.min(5,consecutiveErrors-1)));
    }
}
