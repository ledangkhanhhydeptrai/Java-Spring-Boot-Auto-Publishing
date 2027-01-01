package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveThreadsImportRules;
import com.socialhub.excelimport.service.implement.ExcelMediaList;
import com.socialhub.threads.ThreadsPublishingService;
import java.time.OffsetDateTime;
import java.util.*;

public final class CompanySheetMultiplePhotosVideoSmoke {
    private static final String LABEL="Multiple Photos + Video";
    private static final String VIDEO="https://res.cloudinary.com/test/video/upload/video.mp4";
    private static final String DRIVE_VIDEO="https://drive.google.com/file/d/video123456789/view";
    private static int checks;
    private static String image(int n) { return "https://res.cloudinary.com/test/image/upload/image"+n+".jpg"; }
    private static String driveImage(int n) { return "https://drive.google.com/file/d/image123456789"+n+"/view"; }
    private static void check(boolean condition,String msg) {
        checks++;
        if(!condition) throw new AssertionError(msg);
    }
    private static void rejects(Runnable r,String msg) {
        checks++;
        try { r.run(); } catch(IllegalArgumentException expected) { return; }
        throw new AssertionError(msg);
    }
    private static List<String> cells(String label,int images,boolean drive) {
        var c=new ArrayList<>(Collections.nCopies(25,""));
        c.set(2,"Caption");c.set(6,"Đăng");c.set(10,label);c.set(14,drive?DRIVE_VIDEO:VIDEO);
        for(int i=0;i<images;i++)c.set(15+i,drive?driveImage(i):image(i));
        return c;
    }
    private static CompanySheetRows.Row parse(List<String> c) { return CompanySheetRows.parse(48,c,true); }
    private static void reason(List<String> c,CompanySheetRows.Reason expected) { check(parse(c).reason()==expected,"expected "+expected); }
    public static void main(String[] args) {
        for(int n=2;n<=10;n++){
            for(boolean drive:List.of(false,true)){
                var c=cells(LABEL,n,drive);
                var row=parse(c);
                check(row.reason()==CompanySheetRows.Reason.ELIGIBLE,"eligible");
                check("MIXED_CAROUSEL".equals(row.mediaType()),"mixed type");
                check(row.media().size()==n+1,"complete list");
                for(int i=0;i<n;i++) {
                    var m=row.media().get(i);
                    check(m.column().equals(String.valueOf((char)('P'+i))) && m.expectedType().equals("IMAGE")
                            && m.sourceUrl().equals(drive?driveImage(i):image(i)),"image position");
                }
                check(row.media().getLast().column().equals("O") && row.media().getLast().expectedType().equals("VIDEO"),"video last");
                var types=CompanySheetDraftRules.expectedTypes(row);
                check(DriveThreadsImportRules.isCompanyMixedOrder(types),"publish/import order");
                check(CompanySheetRows.parse(48,c,false).reason()==CompanySheetRows.Reason.TYPE_MISMATCH,"other platforms unchanged");
                List<DriveThreadsImportRules.Asset> assets=new ArrayList<>();
                for(int i=0;i<row.media().size();i++){
                    var m=row.media().get(i);
                    String url=drive?(m.expectedType().equals("VIDEO")?VIDEO:image(i)):m.sourceUrl();
                    assets.add(new DriveThreadsImportRules.Asset(m.sourceUrl(),url,m.expectedType(),drive?"key"+i:null,i+1));
                }
                check(DriveThreadsImportRules.validate(assets,"MIXED_CAROUSEL",true).equals(assets),"mapped order");
                check(CompanySheetDraftRefreshRules.assetsMatch(row,assets),"verified mapping and order");
                check(CompanySheetDraftRules.matchesStoredMedia(row,assets.stream().map(DriveThreadsImportRules.Asset::sourceUrl).toList(),types),"dispatch snapshot");
                var reversed=new ArrayList<>(assets);Collections.reverse(reversed);
                rejects(()->DriveThreadsImportRules.validate(reversed,"MIXED_CAROUSEL",true),"reorder");
                check(!CompanySheetDraftRefreshRules.assetsMatch(row,reversed),"reject reordered stored media");
                var bad=new ArrayList<>(assets);
                var a=bad.get(1);bad.set(1,new DriveThreadsImportRules.Asset(a.sourceUrl(),a.publicUrl(),a.type(),a.mappingKey(),1));
                rejects(()->DriveThreadsImportRules.validate(bad,"MIXED_CAROUSEL",true),"duplicate ordinal");
                rejects(()->DriveThreadsImportRules.validate(assets,"MIXED_CAROUSEL",false),"legacy route gate");
                var receipt=CompanySheetReceiptRules.plan("THREADS",48,row.fingerprint(),c,"123","https://www.threads.com/@test/post/abc",OffsetDateTime.parse("2027-01-01T10:00:00+07:00"));
                check(receipt.state()==CompanySheetReceiptRules.State.READY,"receipt L/M");
                check(CompanySheetApprovalRules.failurePlan(48,row.fingerprint(),c,false)==CompanySheetApprovalRules.FailurePlan.WRITE,"failure plan");
                var edited=new ArrayList<>(c);edited.set(16,drive?driveImage(20):image(20));
                check(!parse(edited).fingerprint().equals(row.fingerprint()),"drift changes fingerprint");
                if(!drive){
                    check(CompanySheetDraftRefreshRules.directAssets(row).equals(assets),"direct refresh");
                    var direct=ExcelMediaList.parse(CompanySheetDraftRules.mediaCell(row),"","MIXED_CAROUSEL");
                    check(direct.stream().map(ExcelMediaList.Item::mediaType).toList().equals(types),"Excel parser order");
                    var publish=assets.stream().map(x->new ThreadsPublishingService.MediaItem(UUID.randomUUID(),x.publicUrl(),x.type())).toList();
                    ThreadsPublishingService.validateMedia(publish,true);
                    for(int i=0;i<publish.size();i++){
                        String form=ThreadsPublishingService.mediaForm(publish.get(i),true);
                        check(form.contains("is_carousel_item=true") && form.startsWith("media_type="+types.get(i)+"&"),"child form");
                    }
                    rejects(()->ThreadsPublishingService.validateMedia(publish,false),"legacy publishing gate");
                }
            }
        }
        var missingVideo=cells(LABEL,2,true);missingVideo.set(14,"");
        reason(missingVideo,CompanySheetRows.Reason.TYPE_MISMATCH);
        reason(cells(LABEL,1,true),CompanySheetRows.Reason.TYPE_MISMATCH);
        reason(cells(LABEL,0,true),CompanySheetRows.Reason.TYPE_MISMATCH);
        var duplicate=cells(LABEL,2,true);duplicate.set(16,duplicate.get(15));reason(duplicate,CompanySheetRows.Reason.INVALID_MEDIA);
        var wrong=cells(LABEL,2,false);wrong.set(15,VIDEO);reason(wrong,CompanySheetRows.Reason.INVALID_MEDIA);
        var waiting=cells(LABEL,2,true);waiting.set(6,"Chờ duyệt");reason(waiting,CompanySheetRows.Reason.NOT_APPROVED);
        waiting.set(6,"Đăng");waiting.set(11,"https://example.test/already");reason(waiting,CompanySheetRows.Reason.EXISTING_LINK);
        waiting.set(11,"");waiting.set(12,"10:00");reason(waiting,CompanySheetRows.Reason.EXISTING_PUBLISH_TIME);
        var blank=cells(LABEL,2,true);blank.set(2,"");check(parse(blank).reason()==CompanySheetRows.Reason.ELIGIBLE,"media-only");
        var sparse=cells(LABEL,2,true);sparse.set(24,sparse.get(16));sparse.set(16,"");
        check(parse(sparse).media().stream().map(CompanySheetRows.Media::column).toList().equals(List.of("P","Y","O")),"sparse columns");
        var old=parse(cells("Single Photo + Video",1,true));
        check(old.media().stream().map(CompanySheetRows.Media::column).toList().equals(List.of("O","P")),"old order preserved");
        reason(cells("Single Photo + Video",2,true),CompanySheetRows.Reason.TYPE_MISMATCH);
        check(!DriveThreadsImportRules.isCompanyMixedOrder(List.of("IMAGE","VIDEO")),"new label requires multiple photos");
        check(!DriveThreadsImportRules.isCompanyMixedOrder(List.of("IMAGE","VIDEO","IMAGE")),"video must be last");
        check(!DriveThreadsImportRules.isCompanyMixedOrder(List.of("IMAGE","IMAGE","REEL")),"no reel carousel");
        var oversized=new ArrayList<>(Collections.nCopies(11,"IMAGE"));oversized.add("VIDEO");
        check(!DriveThreadsImportRules.isCompanyMixedOrder(oversized),"Sheet maximum 11 items");
        System.out.println("V114.10 MULTIPLE PHOTOS + VIDEO: "+checks+" checks PASS");
    }
}
