package com.socialhub.media.drive;

import java.util.List;
import java.util.UUID;
import com.socialhub.media.service.implement.ThreadsVideoProfile;

public final class CompanyThreadsApprovedRevisionSmoke {
    private static int checks;
    private static void check(boolean b){if(!b)throw new AssertionError("revision recovery check "+checks);checks++;}
    private static final String ID="testFile12345";
    private static final String SOURCE="https://drive.google.com/file/d/"+ID+"/view";
    private static DriveMediaPlan.Asset asset(String source,String id,String type,String version){
        return new DriveMediaPlan.Asset(source,id,null,"fixture","VIDEO".equals(type)?"video/mp4":"image/jpeg",
            630567509L,version,"a".repeat(32),type,null);
    }
    private static DriveMediaPlan.Plan plan(List<DriveMediaPlan.Asset> assets,List<String> ignored){
        return new DriveMediaPlan.Plan(assets,ignored,630567509L,"fixture");
    }
    public static void main(String[] args){
        var w=UUID.randomUUID(); var old=asset(SOURCE,ID,"VIDEO","1");var current=asset(SOURCE,ID,"VIDEO","2");
        String k=DriveMediaPlan.assetKey(w,old),local=ThreadsVideoProfile.localVariantKey(k),cloud=ThreadsVideoProfile.variantKey(k);
        String root="https://res.cloudinary.com/test/video/upload/";
        check(!DriveMediaCenterService.matchesLegacyMediaKey(w,current,"VIDEO",local));
        check(DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO",local,plan(List.of(current),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO",local,plan(List.of(asset(SOURCE,"otherFile12345","VIDEO","2")),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO",local,plan(List.of(current,current),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO",local,plan(List.of(current),List.of("ignored"))));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"IMAGE",local,plan(List.of(current),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"REEL",local,plan(List.of(current),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO","unknown",plan(List.of(current),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO",local,plan(List.of(),List.of())));
        check(!DriveMediaCenterService.directVideoRevisionCandidate(SOURCE,"VIDEO",local,plan(List.of(asset(SOURCE,ID,"IMAGE","2")),List.of())));
        check(DriveMediaCenterService.legacyVideoReceipt(local,root+"v1/socialhub/videos/threads_local_"+local+".mp4"));
        check(DriveMediaCenterService.legacyVideoReceipt(k,root+"v1/socialhub/videos/"+k+".mov"));
        check(DriveMediaCenterService.legacyVideoReceipt(cloud,root+ThreadsVideoProfile.TRANSFORMATION+"/v1/socialhub/videos/"+k+".mp4"));
        check(!DriveMediaCenterService.legacyVideoReceipt(local,root+"v1/socialhub/videos/threads_local_"+k+".mp4"));
        check(!DriveMediaCenterService.legacyVideoReceipt(local,"https://example.invalid/video/upload/v1/socialhub/videos/threads_local_"+local+".mp4"));
        check(!DriveMediaCenterService.legacyVideoReceipt(local,root+"v1/socialhub/videos/threads_local_"+local+".mp4?secret=1"));
        check(!DriveMediaCenterService.legacyVideoReceipt(local,root+"v1/socialhub/videos/threads_local_"+local+".mov"));
        check(!DriveMediaCenterService.legacyVideoReceipt(local,root+"v1/other/videos/threads_local_"+local+".mp4"));
        check(!DriveMediaCenterService.legacyVideoReceipt(local,null));
        check(!DriveMediaCenterService.legacyVideoReceipt(null,root+"v1/socialhub/videos/"+k+".mp4"));
        System.out.println("APPROVED DIRECT VIDEO REVISION: "+checks+" checks PASS");
    }
}
