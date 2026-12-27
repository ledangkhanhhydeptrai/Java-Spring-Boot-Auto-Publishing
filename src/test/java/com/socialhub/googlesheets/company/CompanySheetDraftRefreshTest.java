package com.socialhub.googlesheets.company;

import com.socialhub.media.drive.DriveThreadsImportRules;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CompanySheetDraftRefreshTest {
    private static final String A="https://drive.google.com/file/d/aaaaaaaaaaaaa/view";
    private static final String B="https://drive.google.com/file/d/bbbbbbbbbbbbb/view";

    private static CompanySheetRows.Row row(int number,String content,String topic,String status,String media,String link) {
        var cells=new ArrayList<>(Collections.nCopies(25,""));
        cells.set(2,content);cells.set(5,topic);cells.set(6,status);cells.set(10,"Single Photo");
        cells.set(11,link);cells.set(15,media);
        return CompanySheetRows.parse(number,cells,true);
    }
    private static CompanySheetDispatchGuard.Row snapshot(CompanySheetRows.Row row,String platform) {
        return new CompanySheetDispatchGuard.Row(UUID.randomUUID(),UUID.randomUUID(),row.rowNumber(),UUID.randomUUID(),
                "spreadsheet",1,CompanySheetDraftRules.bindingFingerprint(row,true),UUID.randomUUID(),row.content(),platform,row.topic(),row.subject());
    }

    @Test void editedContentAndMediaCanRefreshOnlySameApprovedThreadsRow() {
        var old=row(60,"Old","Topic","Đăng",A,"");
        var next=row(60,"New","Topic","Đăng",B,"");
        assertTrue(CompanySheetDraftRefreshRules.canRefresh(snapshot(old,"THREADS"),next,false));
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(snapshot(old,"FACEBOOK_PAGE"),next,false));
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(snapshot(old,"THREADS"),row(61,"New","Topic","Đăng",B,""),false));
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(snapshot(old,"THREADS"),old,false));
    }

    @Test void approvalAndReceiptGuardsRemainMandatory() {
        var old=snapshot(row(60,"Old","Topic","Đăng",A,""),"THREADS");
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(old,row(60,"New","Topic","Chờ duyệt",B,""),false));
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(old,row(60,"New","Topic","Hoàn thành",B,""),false));
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(old,row(60,"New","Topic","Đăng",B,"https://www.threads.net/@a/post/xyz"),false));
        assertFalse(CompanySheetDraftRefreshRules.canRefresh(old,row(60,"New","Topic","Đăng",B,""),true));
    }

    @Test void topicAndMediaOnlyEditsRemainSupported() {
        var old=snapshot(row(60,"Old","Topic","Đăng",A,""),"THREADS");
        assertTrue(CompanySheetDraftRefreshRules.canRefresh(old,row(60,"Old","New topic","Đăng",A,""),false));
        assertTrue(CompanySheetDraftRefreshRules.canRefresh(old,row(60,"","Topic","Đăng",B,""),false));
    }

    @Test void exactPreparedMediaRequired() {
        var next=row(60,"New","Topic","Đăng",B,"");
        var asset=new DriveThreadsImportRules.Asset(B,"https://res.cloudinary.com/demo/image/upload/new.jpg","IMAGE","drive_v2_"+"a".repeat(64),1);
        assertTrue(CompanySheetDraftRefreshRules.assetsMatch(next,List.of(asset)));
        assertFalse(CompanySheetDraftRefreshRules.assetsMatch(next,List.of()));
        assertFalse(CompanySheetDraftRefreshRules.assetsMatch(next,List.of(new DriveThreadsImportRules.Asset(A,asset.publicUrl(),"IMAGE",asset.mappingKey(),1))));
        assertFalse(CompanySheetDraftRefreshRules.assetsMatch(next,List.of(new DriveThreadsImportRules.Asset(B,asset.publicUrl(),"IMAGE",null,1))));
        assertFalse(CompanySheetDraftRefreshRules.assetsMatch(next,List.of(new DriveThreadsImportRules.Asset(B,asset.publicUrl(),"IMAGE",asset.mappingKey(),2))));
    }
}
