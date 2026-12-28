package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.media.service.implement.ThreadsVideoProfile;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsLocalVideoTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String STREAMS="""
        "streams":[{"codec_type":"video","codec_name":"h264","width":1080,"height":1920,
          "avg_frame_rate":"30/1","pix_fmt":"yuv420p","field_order":"progressive","sample_aspect_ratio":"1:1","bit_rate":"5000000"}]
        """;
    private static CompanyThreadsLocalVideo.Info metadata(double duration) throws Exception {
        return CompanyThreadsLocalVideo.parse(JSON.readTree("{\"format\":{\"duration\":"+duration+"},"+STREAMS+"}"));
    }
    @Test void durationLimitNeverTruncatesLongVideos() throws Exception {
        assertEquals(300.0,metadata(300).duration());
        for(double length:new double[]{300.01,3600,18000}){
            boolean rejected=false;
            try{metadata(length);}catch(CompanyThreadsLocalVideo.Rejected ex){
                rejected=ex.reason==CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED;
            }
            assertTrue(rejected);
        }
    }
    @Test void copyOnlyCompatibleAndWithinBudget() throws Exception {
        assertTrue(CompanyThreadsLocalVideo.canCopy(metadata(120),20_000_000L));
        assertFalse(CompanyThreadsLocalVideo.canCopy(metadata(120),900_000_000L));
    }
    @Test void separateLocalReceiptAndLegacyKeys() {
        String original="drive_v2_"+"a".repeat(64);
        String local=ThreadsVideoProfile.localVariantKey(original);
        String url="https://res.cloudinary.com/demo/video/upload/v123/socialhub/videos/"+ThreadsVideoProfile.localPublicId(local)+".mp4";
        assertTrue(ThreadsVideoProfile.localReceipt("demo",local,url));
        assertFalse(ThreadsVideoProfile.localReceipt("demo",original,url));
        assertFalse(ThreadsVideoProfile.localReceipt("other",local,url));
        assertFalse(ThreadsVideoProfile.localReceipt("demo",local,url+"?x=1"));
        assertFalse(local.equals(ThreadsVideoProfile.variantKey(original)));
    }
    @Test void inputBudgetDoesNotChangeLegacyOrProviderLimit(){
        long mib=1024L*1024;
        var legacy=new DriveMediaPlan.Limits(20,100,5,10*mib,50*mib,250*mib);
        var local=CompanyMediaSizePolicy.localThreads(2048,legacy);
        assertEquals(2048*mib,local.maxVideo());
        assertEquals(1_000_000_000L,CompanyMediaSizePolicy.resolve("THREADS","v23.0",954,legacy).maxVideo());
        assertEquals(95*mib,CompanyMediaSizePolicy.resolve("FACEBOOK_PAGE","v23.0",954,legacy).maxVideo());
        assertEquals(CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX,local.maxImage());
    }
    @Test void realFfmpegRemuxAndTranscode() throws Exception {
        // Portable project tests don't require host binaries; run this integration check on Linux runtime.
        if(!CompanyThreadsLocalVideo.available()){System.out.println("SKIP host FFmpeg integration (Linux binaries absent)");return;}
        var dir=Files.createTempDirectory("socialhub-video-test-");
        try{
            Path input=dir.resolve("compatible.mp4"),output=dir.resolve("out.mp4");
            generate(input,"libx264","30",false);
            assertTrue(CompanyThreadsLocalVideo.prepare(input,output));
            assertTrue(Files.size(output)>0);
            Path other=dir.resolve("mpeg4.mp4"),normalized=dir.resolve("normalized.mp4");
            generate(other,"mpeg4","15",true);
            assertFalse(CompanyThreadsLocalVideo.prepare(other,normalized));
            var verified=CompanyThreadsLocalVideo.inspect(normalized);
            assertEquals("h264",verified.codec());
            assertEquals(30.0,verified.fps());
            assertTrue(Math.abs(verified.duration()-2.0)<0.25);
            assertTrue(verified.audio());
            assertEquals(180,verified.width());
            assertEquals(320,verified.height());
            Path longVideo=dir.resolve("long.mp4"),notCreated=dir.resolve("must-not-cut.mp4");
            var longProcess=new ProcessBuilder("/usr/bin/ffmpeg","-v","error","-nostdin","-y","-f","lavfi","-i",
                    "color=c=black:size=16x16:rate=1","-t","301","-threads","1","-c:v","libx264",longVideo.toString()).start();
            try{assertTrue(longProcess.waitFor(30,TimeUnit.SECONDS));assertEquals(0,longProcess.exitValue());}
            finally{if(longProcess.isAlive())longProcess.destroyForcibly();}
            boolean rejected=false;
            try{CompanyThreadsLocalVideo.prepare(longVideo,notCreated);}
            catch(CompanyThreadsLocalVideo.Rejected ex){rejected=ex.reason==CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED;}
            assertTrue(rejected);
            assertFalse(Files.exists(notCreated));
        }finally{
            try(var files=Files.list(dir)){for(var f:files.toList())Files.deleteIfExists(f);}Files.deleteIfExists(dir);
        }
    }
    private static void generate(Path file,String codec,String fps,boolean audio) throws Exception{
        // Original synthetic color bars and optional silence only; no external media.
        var args=new java.util.ArrayList<>(List.of("/usr/bin/ffmpeg","-v","error","-nostdin","-y",
                "-f","lavfi","-i","testsrc2=size=180x320:rate="+fps));
        if(audio) args.addAll(List.of("-f","lavfi","-i","anullsrc=r=44100:cl=mono","-c:a","aac","-b:a","96k"));
        args.addAll(List.of("-t","2","-threads","2","-c:v",codec,"-b:v","500k","-pix_fmt","yuv420p",file.toString()));
        var p=new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try{assertTrue(p.waitFor(30,TimeUnit.SECONDS));assertEquals(0,p.exitValue());}
        finally{if(p.isAlive())p.destroyForcibly();}
    }
}
