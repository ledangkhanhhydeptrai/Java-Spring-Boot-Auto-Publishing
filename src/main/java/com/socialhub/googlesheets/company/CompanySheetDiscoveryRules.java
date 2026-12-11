package com.socialhub.googlesheets.company;

/** Pure decisions for bounded recurring discovery. */
public final class CompanySheetDiscoveryRules {
    private CompanySheetDiscoveryRules() {}
    public static final int FIRST_ROW=2, MAX_ROW=10001;
    public record Cursor(int nextRow, boolean cycleComplete, int delaySeconds) {}
    public static Cursor afterPage(Integer nextRow) {
        if(nextRow==null) return new Cursor(FIRST_ROW,true,120);
        if(nextRow<FIRST_ROW || nextRow>MAX_ROW) throw new IllegalArgumentException("Invalid next row");
        return new Cursor(nextRow,false,10);
    }
    public static int errorDelay(int consecutiveErrors) {
        if(consecutiveErrors<1) throw new IllegalArgumentException("Invalid error count");
        return Math.min(900, 30*(1 << Math.min(5,consecutiveErrors-1)));
    }
}
