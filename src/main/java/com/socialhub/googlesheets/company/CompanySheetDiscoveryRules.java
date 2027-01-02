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
    static final String LOCAL_VIDEO_DEFERRED = "WAIT_MEDIA_DEFERRED";

    // The existing durable cursor records progress over a deferred row. During that
    // forward sweep, normal pages retain the marker until a new cycle. A confirmed
    // blocking row may instead enter the exact-row path, retaining the media deadline.
    static boolean localDeferralInSweep(String previousState,int startRow,int localDeferredRows) {
        return localDeferredRows>0 || (startRow>FIRST_ROW && LOCAL_VIDEO_DEFERRED.equals(previousState));
    }

    static final String ORDER_HEAD="WAIT_ORDER_HEAD";
    static final String ORDER_DURATION="WAIT_ORDER_HEAD_VIDEO_DURATION";
    static final int DURATION_RECHECK_SECONDS=900;
    static final String ORDER_QUOTA="WAIT_ORDER_HEAD_QUOTA";
    static final String READ_QUOTA="WAIT_GOOGLE_READ_QUOTA";
    static boolean imageHold(String state) {
        return "WAIT_ORDER_HEAD_IMAGE_REJECTED".equals(state)||"WAIT_ORDER_HEAD_IMAGE_IO".equals(state)
                ||"WAIT_ORDER_HEAD_IMAGE_BUSY".equals(state);
    }
    static Cursor imageBlockedCursor(int row,String state) {
        if(row<FIRST_ROW || !imageHold(state))throw new IllegalArgumentException("Invalid image hold");
        return new Cursor(row,false,switch(state){
            case "WAIT_ORDER_HEAD_IMAGE_REJECTED" -> 900;
            case "WAIT_ORDER_HEAD_IMAGE_BUSY" -> 60;
            default -> 120;
        });
    }
    static boolean orderedHead(String state) {
        return ORDER_HEAD.equals(state)||ORDER_QUOTA.equals(state)||ORDER_DURATION.equals(state)||imageHold(state);
    }
    static Cursor durationBlockedCursor(int row) {
        if(row<FIRST_ROW) throw new IllegalArgumentException("Invalid blocking row");
        return new Cursor(row,false,DURATION_RECHECK_SECONDS);
    }
    static boolean keepOrderedHead(CompanySheetDraftService.Preview p,int imported) {
        if(imported>0) return false;
        // No finding means the exact row is now empty or outside the live grid.
        // Bound rows are reconciled by the dispatch guard, not reimported.
        return p.findings().stream().anyMatch(f -> switch(f.reason()) {
            case EMPTY, COMPLETED, EXISTING_LINK, EXISTING_PUBLISH_TIME, NOT_APPROVED -> false;
            default -> switch(f.decision()) {
                case ALREADY_IMPORTED, IMPORTED_HELD, SOURCE_CHANGED, POST_REMOVED -> false;
                default -> true;
            };
        });
    }
    static boolean seekNextApproval(CompanySheetDraftService.Preview p) {
        // A dense page of already-bound/invalid approved rows rarely benefits from
        // an additional full-column read. Ordinary bounded pagination is enough.
        return p.nextRow()!=null && p.eligible()==0 && !p.scanLimitReached() && "THREADS".equals(p.targetPlatform())
                && p.findings().stream().allMatch(f -> switch(f.reason()) {
                    case EMPTY, COMPLETED, EXISTING_LINK, EXISTING_PUBLISH_TIME, NOT_APPROVED -> true;
                    default -> false;
                });
    }
    static int readDelay(int seconds) {
        return Math.max(1,Math.min(86400,seconds))+1;
    }

    public static int errorDelay(int consecutiveErrors) {
        if(consecutiveErrors<1) throw new IllegalArgumentException("Invalid error count");
        return Math.min(900, 30*(1 << Math.min(5,consecutiveErrors-1)));
    }
}
