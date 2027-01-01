package com.socialhub.media.drive;

import com.socialhub.media.service.implement.ThreadsVideoProfile;
import java.util.UUID;

public final class CompanyThreadsLegacyMediaKeySmoke {
    private static int checks;
    private static void check(boolean b){if(!b)throw new AssertionError("legacy revision check "+checks);checks++;}
    private static DriveMediaPlan.Asset asset(String type,long size,String version){
        return new DriveMediaPlan.Asset("https://drive.google.com/file/d/testFile12345/view","testFile12345",null,"fixture",
                "IMAGE".equals(type)?"image/jpeg":"video/mp4",size,version,"a".repeat(32),type,null);
    }
    public static void main(String[] args){
        UUID w=UUID.randomUUID();var img=asset("IMAGE",9_000_000,"1");var vid=asset("VIDEO",200_000_000,"1");
        String i=DriveMediaPlan.assetKey(w,img),v=DriveMediaPlan.assetKey(w,vid);
        String opt="drive_v2_"+DriveMediaPlan.sha256(i+"|threads-cloud-opt-v2");
        check(DriveMediaCenterService.matchesLegacyMediaKey(w,img,"IMAGE",i));
        check(DriveMediaCenterService.matchesLegacyMediaKey(w,img,"IMAGE",opt));
        check(DriveMediaCenterService.matchesLegacyMediaKey(w,vid,"VIDEO",v));
        check(DriveMediaCenterService.matchesLegacyMediaKey(w,vid,"VIDEO",ThreadsVideoProfile.variantKey(v)));
        check(DriveMediaCenterService.matchesLegacyMediaKey(w,vid,"VIDEO",ThreadsVideoProfile.localVariantKey(v)));
        check(!DriveMediaCenterService.matchesLegacyMediaKey(UUID.randomUUID(),img,"IMAGE",i));
        check(!DriveMediaCenterService.matchesLegacyMediaKey(w,asset("IMAGE",9_000_000,"2"),"IMAGE",opt));
        check(!DriveMediaCenterService.matchesLegacyMediaKey(w,vid,"IMAGE",v));
        check(!DriveMediaCenterService.matchesLegacyMediaKey(w,vid,"VIDEO",null));
        check(!DriveMediaCenterService.matchesLegacyMediaKey(w,vid,"VIDEO","drive_v2_"+DriveMediaPlan.sha256(v+"|self-host-v1")));
        System.out.println("LEGACY MEDIA KEY: "+checks+" checks PASS");
    }
}
