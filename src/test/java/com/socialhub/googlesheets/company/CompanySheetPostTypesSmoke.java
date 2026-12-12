package com.socialhub.googlesheets.company;

import com.socialhub.excelimport.service.implement.ExcelMediaList;
import com.socialhub.media.drive.DriveMediaPlan;
import java.time.OffsetDateTime;
import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetRows.Reason.*;

/** Offline checks: no calls to Sheets, Cloudinary, Meta, Unipile or PostgreSQL. */
public final class CompanySheetPostTypesSmoke {
    private static final String IMG = "https://res.cloudinary.com/demo/image/upload/photo";
    private static final String VID = "https://res.cloudinary.com/demo/video/upload/video.mp4";
    private static final String DRIVE = "https://drive.google.com/file/d/Abcdef12345/view";
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + (checks + 1));
        checks++;
    }
    private static List<String> cells(String type) {
        var r = new ArrayList<>(Collections.nCopies(25, ""));
        r.set(2, "Content"); r.set(3,"CTA"); r.set(5,"Topic"); r.set(6,"Đăng"); r.set(10,type);
        return r;
    }
    private static List<String> edit(List<String> row,int column,String value) {
        var r = new ArrayList<>(row); r.set(column,value); return r;
    }
    private static CompanySheetRows.Row parse(List<String> row) { return CompanySheetRows.parse(6,row); }
    private static CompanySheetRows.Row eligible(List<String> r,String expected,int count) {
        var row=parse(r); check(row.reason()==ELIGIBLE); check(expected.equals(row.mediaType()));
        check(row.media().size()==count); check(row.fingerprint()!=null); return row;
    }
    private static void reject(List<String> r,CompanySheetRows.Reason expected) { check(parse(r).reason()==expected); }
    private static String oldFingerprint(String type,String column,String url,String mediaType) {
        var b=new StringBuilder();
        for(String f:List.of("Content","CTA","Topic",type,column,url,mediaType)) b.append(f.length()).append(':').append(f);
        return DriveMediaPlan.sha256(b.toString());
    }
    public static void main(String[] args) {
        checks=0;
        var textCells=cells("Text"); var text=eligible(textCells,"TEXT",0);
        check(text.content().equals("Content\n\nCTA"));
        check(CompanySheetDraftRules.explicitType(text).equals("TEXT"));
        check(CompanySheetDraftRules.mediaCell(text).isEmpty());
        check(CompanySheetDraftRules.expectedTypes(text).isEmpty());
        check(ExcelMediaList.parse("","","TEXT").isEmpty());
        check(CompanySheetDraftRules.matchesStoredMedia(text,List.of(),List.of()));
        check(!CompanySheetDraftRules.matchesStoredMedia(text,List.of(IMG),List.of("IMAGE")));
        check(!CompanySheetDraftRules.matchesStoredMedia(text,List.of(),List.of("IMAGE")));
        check(CompanySheetDraftRules.supportedGroupMedia(text));
        check(CompanySheetDraftRules.decide(text,Map.of(),Set.of(),new HashSet<>(),false,true)==CompanySheetDraftRules.Decision.READY);
        var binding=new CompanySheetDraftRules.Binding(6,text.fingerprint(),true);
        check(CompanySheetDraftRules.decide(text,Map.of(6,binding),Set.of(),new HashSet<>(),false,true)==CompanySheetDraftRules.Decision.ALREADY_IMPORTED);
        check(eligible(cells(" TEXT "),"TEXT",0).fingerprint().equals(text.fingerprint()));
        reject(edit(textCells,2,""),MISSING_CONTENT);
        reject(edit(textCells,6,""),NOT_APPROVED);
        reject(edit(textCells,6,"Hoàn thành"),COMPLETED);
        reject(edit(textCells,11,"https://www.threads.com/@demo/post/old"),EXISTING_LINK);
        reject(edit(textCells,12,"12/12/2026 12:00:00"),EXISTING_PUBLISH_TIME);
        reject(edit(textCells,14,VID),TYPE_MISMATCH);
        reject(edit(textCells,15,IMG),TYPE_MISMATCH);
        reject(edit(textCells,4,DRIVE),TYPE_MISMATCH);
        reject(cells(""),MISSING_MEDIA);
        reject(cells("Video"),MISSING_MEDIA);
        reject(cells("Single Photo"),MISSING_MEDIA);
        var oneCells=edit(cells("Single Photo"),15,IMG+"1.jpg");
        var one=eligible(oneCells,"IMAGE",1);
        check(one.fingerprint().equals(oldFingerprint("IMAGE","P",IMG+"1.jpg","IMAGE")));
        check(CompanySheetDraftRules.supportedGroupMedia(one));
        check(CompanySheetDraftRules.matchesStoredMedia(one,List.of(IMG+"1.jpg"),List.of("IMAGE")));
        check(!CompanySheetDraftRules.matchesStoredMedia(one,List.of(),List.of()));
        check(!CompanySheetDraftRules.matchesStoredMedia(one,List.of(IMG+"2.jpg"),List.of("IMAGE")));
        check(!CompanySheetDraftRules.matchesStoredMedia(one,List.of(IMG+"1.jpg"),List.of("VIDEO")));
        reject(edit(oneCells,16,IMG+"2.jpg"),TYPE_MISMATCH);
        reject(edit(cells("Single Photo"),14,VID),TYPE_MISMATCH);
        reject(edit(cells("Single Photo"),15,VID),INVALID_MEDIA);
        var manyCells=cells("Multiple Photos");
        for(int i=15;i<25;i++)manyCells.set(i,IMG+i+".jpg");
        var many=eligible(manyCells,"CAROUSEL",10);
        check(CompanySheetDraftRules.supportedGroupMedia(many));
        check(CompanySheetDraftRules.explicitType(many).equals("IMAGE"));
        check(CompanySheetDraftRules.expectedTypes(many).equals(Collections.nCopies(10,"IMAGE")));
        var mediaSources=many.media().stream().map(CompanySheetRows.Media::sourceUrl).toList();
        check(CompanySheetDraftRules.matchesStoredMedia(many,mediaSources,Collections.nCopies(10,"IMAGE")));
        check(!CompanySheetDraftRules.matchesStoredMedia(many,mediaSources.reversed(),Collections.nCopies(10,"IMAGE")));
        eligible(edit(edit(cells("Multiple Photos"),15,IMG+"1.jpg"),24,IMG+"2.jpg"),"CAROUSEL",2);
        reject(edit(cells("Multiple Photos"),15,IMG+"1.jpg"),TYPE_MISMATCH);
        reject(edit(manyCells,16,manyCells.get(15)),INVALID_MEDIA);
        reject(edit(manyCells,14,VID),TYPE_MISMATCH);
        var video=eligible(edit(cells("Video"),14,VID),"VIDEO",1);
        check(video.fingerprint().equals(oldFingerprint("VIDEO","O",VID,"VIDEO")));
        check(CompanySheetDraftRules.supportedGroupMedia(video));
        check(CompanySheetDraftRules.matchesStoredMedia(video,List.of(VID),List.of("VIDEO")));
        var videoDrive=eligible(edit(cells("Video"),14,DRIVE),"VIDEO",1);
        check(videoDrive.fingerprint().equals(oldFingerprint("VIDEO","O",DRIVE,"VIDEO")));
        reject(edit(edit(cells("Video"),14,VID),15,IMG+"1.jpg"),TYPE_MISMATCH);
        reject(edit(cells("Video"),14,IMG+"1.jpg"),INVALID_MEDIA);
        var reel=eligible(edit(cells("Reels"),14,VID),"REEL",1);
        var singular=eligible(edit(cells("Reel"),14,VID),"REEL",1);
        check(reel.fingerprint().equals(singular.fingerprint()));
        check(reel.fingerprint().equals(oldFingerprint("REEL","O",VID,"VIDEO")));
        check(!reel.fingerprint().equals(video.fingerprint()));
        check(CompanySheetDraftRules.explicitType(reel).equals("REEL"));
        check(CompanySheetDraftRules.expectedTypes(reel).equals(List.of("REEL")));
        check(CompanySheetDraftRules.matchesStoredMedia(reel,List.of(VID),List.of("REEL")));
        check(!CompanySheetDraftRules.matchesStoredMedia(reel,List.of(VID),List.of("VIDEO")));
        check(!CompanySheetDraftRules.supportedGroupMedia(reel));
        check(ExcelMediaList.parse(VID,"","REEL").getFirst().mediaType().equals("REEL"));
        eligible(edit(cells("Reels"),14,DRIVE),"REEL",1);
        reject(cells("Reels"),MISSING_MEDIA);
        reject(edit(cells("Reels"),15,IMG+"1.jpg"),TYPE_MISMATCH);
        reject(edit(edit(cells("Reels"),14,VID),15,IMG+"1.jpg"),TYPE_MISMATCH);
        reject(edit(cells("Unknown"),14,VID),TYPE_MISMATCH);
        var time=OffsetDateTime.parse("2026-12-12T06:12:11Z");
        String link="https://www.threads.com/@demo/post/ABC123";
        for (var r:List.of(textCells,oneCells,manyCells,edit(cells("Video"),14,VID),edit(cells("Reels"),14,VID))) {
            var p=CompanySheetReceiptRules.plan(6,parse(r).fingerprint(),r,"123",link,time);
            check(p.state()==CompanySheetReceiptRules.State.READY);
            check(p.proposedCells().equals(Map.of("G6","Hoàn thành","L6",link,"M6","12/12/2026 13:12:11")));
        }
        System.out.println("CompanySheetPostTypes: "+checks+" checks PASS");
    }
}
