package com.socialhub.googlesheets.company;

import com.socialhub.common.ApiException;
import com.socialhub.media.drive.DriveMediaCenterService;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class CompanySheetMediaPreparationSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if(!ok) throw new AssertionError("Check "+(checks+1));
        checks++;
    }
    private static DriveMediaCenterService.Item item(String id,String type) {
        return new DriveMediaCenterService.Item(id,"test",type,100,"v1",null,"PLANNED");
    }
    private static DriveMediaCenterService.Result result(List<DriveMediaCenterService.Item> items,List<String> ignored) {
        return new DriveMediaCenterService.Result(true,"test",100,items,ignored);
    }
    private static void reject(DriveMediaCenterService.Result r,String type) {
        try { CompanySheetDraftService.requireSingleMedia(r,type); throw new AssertionError("Expected rejection"); }
        catch(ApiException e) { check(e.status.value()==409); }
    }
    public static void main(String[] args) {
        var video=item("id","VIDEO"); var image=item("id2","IMAGE");
        CompanySheetDraftService.requireSingleMedia(result(List.of(video),List.of()),"VIDEO"); check(true);
        CompanySheetDraftService.requireSingleMedia(result(List.of(image),List.of()),"IMAGE"); check(true);
        reject(result(List.of(video),List.of()),"IMAGE");
        reject(result(List.of(video,image),List.of()),"VIDEO");
        reject(result(List.of(),List.of()),"VIDEO");
        reject(result(List.of(video),List.of("ignored")),"VIDEO");
        reject(result(List.of(item(null,"VIDEO")),List.of()),"VIDEO");
        reject(result(List.of(item(" ","VIDEO")),List.of()),"VIDEO");
        reject(null,"VIDEO");
        check(!CompanySheetDraftService.mediaBudgetReached(0,0));
        check(!CompanySheetDraftService.mediaBudgetReached(4,0));
        check(CompanySheetDraftService.mediaBudgetReached(5,0));
        check(!CompanySheetDraftService.mediaBudgetReached(1,TimeUnit.SECONDS.toNanos(119)));
        check(CompanySheetDraftService.mediaBudgetReached(1,TimeUnit.SECONDS.toNanos(121)));
        System.out.println("Company Sheet media preparation rules PASS: "+checks);
    }
}
