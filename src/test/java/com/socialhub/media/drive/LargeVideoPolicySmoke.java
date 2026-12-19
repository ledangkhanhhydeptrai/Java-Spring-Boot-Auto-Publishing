package com.socialhub.media.drive;

import java.util.List;
import java.util.Set;

/** Standalone smoke: metadata only; allocates no large video and calls no provider. */
public final class LargeVideoPolicySmoke {
    private static final String ID="mediaFile001", URL="https://drive.google.com/file/d/"+ID+"/view";
    private static void check(boolean pass) {if(!pass)throw new AssertionError();}
    private static DriveMediaPlan.Plan plan(DriveMediaPlan.Limits limits,String mime,long bytes,boolean authorized) {
        return DriveMediaPlan.plan(URL,"",authorized?Set.of(ID):Set.of(),new DriveMediaPlan.Drive(){
            public DriveMediaPlan.FileInfo get(String id,String key) {
                return new DriveMediaPlan.FileInfo(id,key,"media",mime,bytes,"1","0".repeat(32),true,false,null);
            }
            public List<DriveMediaPlan.FileInfo> children(DriveMediaPlan.FileInfo folder){return List.of();}
        },limits);
    }
    private static void reject(DriveMediaPlan.Limits limits,String mime,long bytes) {
        try {plan(limits,mime,bytes,true); throw new AssertionError("expected size rejection");}
        catch(DriveMediaPlan.MediaSizeException e){check(e.bytes==bytes && e.limit<bytes);}
    }
    public static void main(String[] args) {
        long mb=1024L*1024;
        var legacy=new DriveMediaPlan.Limits(3000,5000,10,10*mb,50*mb,1024*mb);
        var threads=CompanyMediaSizePolicy.resolve("THREADS","v23.0",954,legacy);
        check(threads.maxVideo()==1_000_000_000L && threads.maxImage()==30*1024L*1024);
        check(plan(threads,"video/mp4",75*mb,true).bytes()==75*mb);
        reject(legacy,"video/mp4",75*mb);
        check(plan(threads,"video/mp4",560*mb,true).bytes()==560*mb);
        check(plan(threads,"video/mp4",1_000_000_000L,true).bytes()==1_000_000_000L);
        reject(threads,"video/mp4",1_000_000_001L);
        reject(CompanyMediaSizePolicy.resolve("THREADS","v23.0",95,legacy),"video/mp4",95*mb+1);
        reject(threads,"image/jpeg",30*1024L*1024+1);
        check(plan(threads,"image/jpeg",12_505_020,true).bytes()==12_505_020);
        check(plan(threads,"image/jpeg",8_000_000,true).bytes()==8_000_000);
        var page23=CompanyMediaSizePolicy.resolve("FACEBOOK_PAGE","v23.0",954,legacy);
        var page27=CompanyMediaSizePolicy.resolve("FACEBOOK_PAGE","v27.0",95,legacy);
        check(page23.maxVideo()==95*mb);
        check(page23.maxImage()==10_000_000L && page27.maxImage()==4_000_000L);
        check(CompanyMediaSizePolicy.resolve("FACEBOOK_GROUP","v23.0",95,legacy)==legacy);
        check(CompanyMediaSizePolicy.resolve(null,"v23.0",95,legacy)==legacy);
        check(CompanyMediaSizePolicy.resolve("THREADS","v23.0",50,legacy).maxVideo()==50*mb);
        try {CompanyMediaSizePolicy.resolve("THREADS","v23.0",1024,legacy);throw new AssertionError();}
        catch(IllegalArgumentException expected){}
        try {plan(threads,"video/mp4",1000*mb,false);throw new AssertionError();}
        catch(IllegalArgumentException expected){check(!(expected instanceof DriveMediaPlan.MediaSizeException));}
        System.out.println("LARGE VIDEO POLICY SMOKE PASS");
    }
}
