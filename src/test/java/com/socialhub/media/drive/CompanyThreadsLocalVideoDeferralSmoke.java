package com.socialhub.media.drive;

import com.socialhub.media.service.implement.ThreadsVideoNormalizer;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Real local FFmpeg/FFprobe and streaming validation, synthetic media only.
 * Runs without Google, Meta, Cloudinary, database or credentials. */
public final class CompanyThreadsLocalVideoDeferralSmoke {
    private static int checks;
    private static void check(boolean condition,String message){
        if(!condition)throw new AssertionError(message);
        checks++;
    }
    private static String md5(byte[] data) throws Exception{
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
    }
    private static void verification(Path file,long size,String checksum,BoundedVideoBody.VerificationReason expected) throws Exception {
        try {BoundedVideoBody.verify(file,size,checksum);throw new AssertionError("expected rejection");}
        catch(BoundedVideoBody.VerificationFailure failure){check(failure.reason==expected,"wrong verification classification");}
    }
    private static void generate(Path file,String codec,String fps) throws Exception {
        var p=new ProcessBuilder("/usr/bin/ffmpeg","-v","error","-nostdin","-y","-f","lavfi","-i",
                "testsrc2=size=180x320:rate="+fps,"-t","2","-threads","2","-c:v",codec,
                "-b:v","500k","-pix_fmt","yuv420p",file.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {check(p.waitFor(30,TimeUnit.SECONDS) && p.exitValue()==0,"generate synthetic video");}
        finally {if(p.isAlive())p.destroyForcibly();}
    }
    private static void cooldown() throws Exception {
        // Only exercise the revision-specific cooldown before any filesystem/provider access.
        var drive=new DriveMediaCenterService(null,null,null,null,null,null,null);
        var backoff=DriveMediaCenterService.class.getDeclaredMethod("localVideoBackoff",String.class,DriveMediaCenterService.LocalVideoDeferred.Reason.class);
        var upload=DriveMediaCenterService.class.getDeclaredMethod("uploadLocalThreadsVideo",UUID.class,DriveMediaPlan.Asset.class,String.class);
        backoff.setAccessible(true); upload.setAccessible(true);
        var key="synthetic-local-revision";
        var workspace=UUID.randomUUID();
        var asset=new DriveMediaPlan.Asset("synthetic","synthetic-id",null,"test.mp4","video/mp4",100,"1","a".repeat(32),"VIDEO",null);
        backoff.invoke(drive,key,DriveMediaCenterService.LocalVideoDeferred.Reason.ENCODE);
        for(int i=0;i<3;i++) {
            try{upload.invoke(drive,workspace,asset,key);throw new AssertionError("cooldown was ignored");}
            catch(InvocationTargetException ex){
                check(ex.getCause() instanceof DriveMediaCenterService.LocalVideoDeferred d
                    && d.reason()==DriveMediaCenterService.LocalVideoDeferred.Reason.ENCODE,"cooldown preserves local classification");
            }
        }
        backoff.invoke(drive,key,null);
        try{upload.invoke(drive,workspace,asset,key);throw new AssertionError("global cooldown was ignored");}
        catch(InvocationTargetException ex){check(ex.getCause() instanceof ThreadsVideoNormalizer.Pending,"global pending must stay global");}
        // Cache is workspace + immutable revision, independent of delivery provider key.
        var cache=DriveMediaCenterService.class.getDeclaredField("rejectedVideos");
        cache.setAccessible(true);
        var entry=Class.forName("com.socialhub.media.drive.DriveMediaCenterService$VideoInputRejection")
                .getDeclaredConstructor(CompanyThreadsLocalVideo.Reason.class,long.class);
        entry.setAccessible(true);
        java.util.Map.class.getMethod("put",Object.class,Object.class).invoke(cache.get(drive),
                DriveMediaPlan.assetKey(workspace,asset),
                entry.newInstance(CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED,301000L));
        for(String providerKey:List.of(key,"different-provider")){
            try{upload.invoke(drive,workspace,asset,providerKey);throw new AssertionError("permanent cache missed");}
            catch(InvocationTargetException ex){
                check(ex.getCause() instanceof DriveMediaCenterService.VideoRejected r && r.reason.equals("VIDEO_DURATION_EXCEEDED"),"same revision permanently rejected");
            }
        }
        var replacement=new DriveMediaPlan.Asset("synthetic","synthetic-id",null,"test.mp4","video/mp4",100,"2","b".repeat(32),"VIDEO",null);
        for(var pair:List.of(java.util.Map.entry(workspace,replacement),java.util.Map.entry(UUID.randomUUID(),asset))){
            try{upload.invoke(drive,pair.getKey(),pair.getValue(),key);throw new AssertionError("transient sentinel expected");}
            catch(InvocationTargetException ex){check(ex.getCause() instanceof ThreadsVideoNormalizer.Pending,"no cross-revision or cross-workspace permanent cache");}
        }

    }
    public static void main(String[] args) throws Exception {
        var dir=Files.createTempDirectory("socialhub-video-deferral-test-");
        try {
            var data=new byte[]{0,0,0,12,'f','t','y','p','m','p','4','2'};
            Path stream=dir.resolve("stream.mp4");
            Files.write(stream,data);
            BoundedVideoBody.verify(stream,data.length,md5(data));checks++;
            verification(stream,data.length+1,md5(data),BoundedVideoBody.VerificationReason.INPUT_SIZE_CHANGED);
            verification(stream,data.length,"0".repeat(32),BoundedVideoBody.VerificationReason.INPUT_CHECKSUM_CHANGED);
            byte[] invalid=new byte[data.length];Files.write(stream,invalid);
            verification(stream,data.length,md5(data),BoundedVideoBody.VerificationReason.INPUT_CHECKSUM_CHANGED);
            verification(stream,data.length,md5(invalid),BoundedVideoBody.VerificationReason.INPUT_SIGNATURE_MISMATCH);
            cooldown();
            if(CompanyThreadsLocalVideo.available()){
                Path good=dir.resolve("good.mp4"), remux=dir.resolve("remux.mp4");
                generate(good,"libx264","30");
                check(CompanyThreadsLocalVideo.prepare(good,remux),"compatible video still remuxes");
                var info=CompanyThreadsLocalVideo.inspect(remux);
                check("h264".equals(info.codec()) && info.duration()>1.75 && info.duration()<2.25,"verified remux");
                Path other=dir.resolve("other.mp4"), normalized=dir.resolve("normalized.mp4");
                generate(other,"mpeg4","15");
                check(!CompanyThreadsLocalVideo.prepare(other,normalized),"incompatible video still transcodes");
                info=CompanyThreadsLocalVideo.inspect(normalized);
                check("h264".equals(info.codec()) && info.fps()==30.0 && info.width()==180 && info.height()==320,"verified transcode");
                try{CompanyThreadsLocalVideo.prepare(stream,dir.resolve("bad.mp4"));throw new AssertionError("bad video was accepted");}
                catch(CompanyThreadsLocalVideo.PreparationFailure failure){
                    check(failure.stage==CompanyThreadsLocalVideo.Stage.INPUT_PROBE,"safe input-probe classification");
                    check(!Files.exists(dir.resolve("bad.mp4")),"no partial verified output");
                }
                // Wrong output directory provokes an encoder failure after valid input.
                try{CompanyThreadsLocalVideo.prepare(good,dir.resolve("not-a-directory/out.mp4"));throw new AssertionError("invalid output path accepted");}
                catch(CompanyThreadsLocalVideo.PreparationFailure failure){
                    check(failure.stage==CompanyThreadsLocalVideo.Stage.ENCODE && failure.code==CompanyThreadsLocalVideo.FailureCode.PROCESS_EXIT,
                            "safe encoder classification");
                }
                System.out.println("REAL FFMPEG/FFPROBE REMUX, TRANSCODE, FAILURE CLASSIFICATION PASS");
            }else System.out.println("SKIP real FFmpeg integration: Linux binaries unavailable");
        } finally {
            try(var files=Files.list(dir)){for(var p:files.toList())Files.deleteIfExists(p);}
            Files.deleteIfExists(dir);
        }
        System.out.println("LOCAL VIDEO VERIFICATION AND COOLDOWN: "+checks+" checks PASS");
    }
}
