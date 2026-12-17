package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveThreadsImportRules;
import java.util.*;
import java.time.OffsetDateTime;

/** Executable pure regression tests: no DB, network, or provider mutations. */
public final class CompanySheetMixedCarouselSmoke {
    private static final String V="https://drive.google.com/file/d/video123456789/view?usp=drive_link";
    private static final String I="https://drive.google.com/file/d/image123456789/view?usp=drive_link";
    private static void check(boolean ok) { if(!ok) throw new AssertionError(); }
    private static void rejects(Runnable r) {
        try { r.run(); } catch(IllegalArgumentException e) { return; }
        throw new AssertionError("invalid media accepted");
    }
    private static List<String> cells(String k) {
        var r=new ArrayList<>(Collections.nCopies(25,""));
        r.set(2,"Caption");r.set(6,"Đăng");r.set(10,k);r.set(14,V);r.set(15,I);
        return r;
    }
    public static void main(String[] args) {
        for(String label: List.of("Video","Multiple Photos","Carousel","Reel","","Video + ảnh","Single Photo + Video")) {
            var c=cells(label);
            var row=CompanySheetRows.parse(2,c,true);
            check(row.reason()==CompanySheetRows.Reason.ELIGIBLE);
            check(row.mediaType().equals("MIXED_CAROUSEL"));
            check(CompanySheetDraftRules.explicitType(row).equals("MIXED_CAROUSEL"));
            check(CompanySheetDraftRules.matchesStoredMedia(row,List.of(V,I),List.of("VIDEO","IMAGE")));
            check(!CompanySheetDraftRules.matchesStoredMedia(row,List.of(I,V),List.of("IMAGE","VIDEO")));
            check(CompanySheetRows.parse(2,c).reason()==CompanySheetRows.Reason.TYPE_MISMATCH);
            var receipt=CompanySheetReceiptRules.plan("THREADS",2,row.fingerprint(),c,"123","https://www.threads.com/@test/post/abc",OffsetDateTime.parse("2026-12-17T12:00:00+07:00"));
            check(receipt.state()==CompanySheetReceiptRules.State.READY);
            check(CompanySheetApprovalRules.failurePlan(2,row.fingerprint(),c,false)==CompanySheetApprovalRules.FailurePlan.WRITE);
        }
        var onlyPhoto=cells("Single Photo + Video");onlyPhoto.set(14,"");
        check(CompanySheetRows.parse(2,onlyPhoto,true).reason()==CompanySheetRows.Reason.TYPE_MISMATCH);
        var onlyVideo=cells("Single Photo + Video");onlyVideo.set(15,"");
        check(CompanySheetRows.parse(2,onlyVideo,true).reason()==CompanySheetRows.Reason.TYPE_MISMATCH);
        var extra=cells("Single Photo + Video");extra.set(16,"https://drive.google.com/file/d/other123456789/view");
        check(CompanySheetRows.parse(2,extra,true).reason()==CompanySheetRows.Reason.TYPE_MISMATCH);
        var duplicate=cells("Video");duplicate.set(15,V);
        check(CompanySheetRows.parse(2,duplicate,true).reason()==CompanySheetRows.Reason.INVALID_MEDIA);
        check(CompanySheetRows.parse(2,cells("Text"),true).reason()==CompanySheetRows.Reason.TYPE_MISMATCH);
        var unapproved=cells("Video");unapproved.set(6,"Chờ duyệt");
        check(CompanySheetRows.parse(2,unapproved,true).reason()==CompanySheetRows.Reason.NOT_APPROVED);
        var video=new DriveThreadsImportRules.Asset(V,"https://res.cloudinary.com/test/video/upload/a.mp4","VIDEO","v",1);
        var image=new DriveThreadsImportRules.Asset(I,"https://res.cloudinary.com/test/image/upload/a.jpg","IMAGE","i",2);
        var media=List.of(video,image);
        check(DriveThreadsImportRules.validate(media,"MIXED_CAROUSEL",true).equals(media));
        rejects(()->DriveThreadsImportRules.validate(media,"MIXED_CAROUSEL"));
        rejects(()->DriveThreadsImportRules.validate(media,"VIDEO",true));
        rejects(()->DriveThreadsImportRules.validate(List.of(image,video),"MIXED_CAROUSEL",true));
        rejects(()->DriveThreadsImportRules.validate(List.of(video),"MIXED_CAROUSEL",true));
        rejects(()->DriveThreadsImportRules.validate(List.of(video,image,image),"MIXED_CAROUSEL",true));
        System.out.println("COMPANY THREADS MIXED CAROUSEL SMOKE PASS");
    }
}
