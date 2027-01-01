package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.FailureCode;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.Info;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.PixelFormat;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.ProcessMetrics;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Local, synthetic FFmpeg fixtures; no provider, company data or network. */
public final class CompanyThreadsPixelFormatSmoke {
    private static int checks;
    private static void check(boolean condition,String message) {
        if(!condition) throw new AssertionError(message);
        checks++;
    }
    private static Info parsed(String literal) throws Exception {
        var json=new ObjectMapper().readTree("""
            {"format":{"duration":2},"streams":[{"codec_type":"video","codec_name":"h264",
            "width":128,"height":96,"avg_frame_rate":"30/1","field_order":"progressive",
            "sample_aspect_ratio":"1:1","bit_rate":"100000"%s}]}
            """.formatted(literal));
        return CompanyThreadsLocalVideo.parse(json);
    }
    private static Info infoFor(String pixel) throws Exception {
        return parsed(",\"pix_fmt\":"+new ObjectMapper().writeValueAsString(pixel));
    }
    private static void reject(Info input,Info output,PixelFormat expected) throws Exception {
        var metrics=new ProcessMetrics(12,100,CompanyThreadsLocalVideo.MAX_OUTPUT,60000);
        try {
            CompanyThreadsLocalVideo.verifyOutput(input,output,100,false,metrics);
            throw new AssertionError("unsupported output accepted");
        } catch(CompanyThreadsLocalVideo.VerificationFailure ex) {
            check(ex.code==FailureCode.OUTPUT_PIXEL_FORMAT,"pixel-specific failure");
            check(ex.details.inputPixelFormat()==PixelFormat.YUVJ420P,"exact input diagnostic");
            check(ex.details.outputPixelFormat()==expected,"exact output diagnostic");
            check(ex.details.expectedPixelFormat()==PixelFormat.YUV420P,"expected diagnostic");
            check(!ex.details.streamCopy(),"attempt kind retained");
            var wrapped=new CompanyThreadsLocalVideo.PreparationFailure(CompanyThreadsLocalVideo.Stage.OUTPUT_VERIFY,ex);
            check(wrapped.verification==ex.details && wrapped.code==ex.code && wrapped.metrics==metrics,
                    "typed diagnostics reach DriveMediaCenterService logging");
            check(!wrapped.verification.toString().contains("SECRET"),"no raw probe strings in log");
        }
    }
    private static void parser() throws Exception {
        Info full=infoFor("yuvj420p"), good=infoFor("yuv420p");
        check(full.pixel().equals("yuvj420p"),"parser reads exact full-range value");
        check(good.pixel().equals("yuv420p"),"parser reads exact limited-range value");
        check(!CompanyThreadsLocalVideo.canCopy(full,100),"full-range source is encoded");
        check(CompanyThreadsLocalVideo.canCopy(good,100),"compatible limited source remains copyable");
        check(!CompanyThreadsLocalVideo.canCopy(infoFor("yuv420p10le"),100),"10-bit requires encoding");
        CompanyThreadsLocalVideo.verifyOutput(full,good,100,false,new ProcessMetrics(12,100,250000000,60000));checks++;
        reject(full,full,PixelFormat.YUVJ420P);
        reject(full,infoFor("yuv420p10le"),PixelFormat.YUV420P10LE);
        reject(full,infoFor("yuv422p"),PixelFormat.YUV422P);
        reject(full,infoFor("yuv444p"),PixelFormat.YUV444P);
        reject(full,infoFor("YUV420P"),PixelFormat.OTHER);
        reject(full,infoFor("yuv420p "),PixelFormat.OTHER);
        reject(full,infoFor("SECRET\nFAKE LOG"),PixelFormat.OTHER);
        reject(full,parsed(""),PixelFormat.UNKNOWN);
        reject(full,infoFor(""),PixelFormat.UNKNOWN);
        reject(full,infoFor("unknown"),PixelFormat.UNKNOWN);
        reject(full,infoFor("N/A"),PixelFormat.UNKNOWN);
    }
    private static void ffmpeg(Path output,Duration timeout,String... args) throws Exception {
        var command=new ArrayList<>(List.of("/usr/bin/ffmpeg","-hide_banner","-v","error","-nostdin","-y",
                "-max_alloc","134217728","-threads","2","-filter_threads","1"));
        command.addAll(List.of(args)); command.add(output.toString());
        CompanyThreadsLocalVideo.run(command,null,output,64*1024*1024,timeout);
    }
    private static int pixel(Path input,Path raw,String crop,String format) throws Exception {
        ffmpeg(raw,Duration.ofSeconds(20),"-i",input.toString(),"-vf",crop,"-frames:v","1",
                "-pix_fmt",format,"-f","rawvideo");
        byte[] b=Files.readAllBytes(raw);
        check(b.length==6,"2x2 8-bit YUV420 sample");
        return Byte.toUnsignedInt(b[0]);
    }
    private static void levels(Path input,Path output,Path dir,boolean full,String label) throws Exception {
        String sourcePixel=full?"yuvj420p":"yuv420p";
        int black= pixel(input,dir.resolve(label+"-in-black.raw"),"crop=2:2:20:20",sourcePixel);
        int white= pixel(input,dir.resolve(label+"-in-white.raw"),"crop=2:2:800:20",sourcePixel);
        int convertedBlack=pixel(output,dir.resolve(label+"-out-black.raw"),"crop=2:2:20:20","yuv420p");
        int convertedWhite=pixel(output,dir.resolve(label+"-out-white.raw"),"crop=2:2:700:20","yuv420p");
        check(Math.abs(black-(full?0:16))<=3 && Math.abs(white-(full?255:235))<=3,"fixture has known luma range");
        check(Math.abs(convertedBlack-16)<=3 && Math.abs(convertedWhite-235)<=3,"actual sample conversion, not mere retag");
        System.out.printf(Locale.ROOT,"%s LUMA: %d/%d -> %d/%d%n",label,black,white,convertedBlack,convertedWhite);
    }
    private static void tall(Path dir,boolean full,boolean longFixture) throws Exception {
        String label=full?"FULL":"LIMITED";
        Path input=dir.resolve(label+".mp4"),out=dir.resolve(label+"-out.mp4");
        String seconds=longFixture && full?"20.9":"1.2";
        String range=full?"pc":"tv";
        ffmpeg(input,Duration.ofSeconds(180),"-f","lavfi","-i",
                "color=c=black:size=1180x2556:rate=7494/125,drawbox=x=590:y=0:w=590:h=2556:color=white:t=fill",
                "-f","lavfi","-i","anullsrc=r=48000:cl=stereo","-t",seconds,
                "-vf","scale=out_range="+range+",format=yuv420p","-c:v","libx264","-preset","veryfast",
                "-threads","2","-color_range",range,"-c:a","aac","-b:a","128k");
        var original=CompanyThreadsLocalVideo.inspect(input);
        check(original.pixel().equals(full?"yuvj420p":"yuv420p"),"fixture probe matches expected pixel name");
        check(original.width()==1180 && original.height()==2556 && Math.abs(original.fps()-59.952)<.001,"row48-shaped fixture");
        check(!CompanyThreadsLocalVideo.prepare(input,out,360,failure->{throw new AssertionError("unexpected retry");}),
                "tall video re-encoded once");
        var result=CompanyThreadsLocalVideo.inspect(out);
        check(result.pixel().equals("yuv420p"),"strict output yuv420p");
        check(result.width()==886 && result.height()==1920,"unchanged scale");
        check(Math.abs(result.fps()-original.fps())<.001 && Math.abs(result.duration()-original.duration())<=.25,
                "unchanged FPS/duration guards");
        check(result.audio() && result.audioCodec().equals("aac") && result.sampleRate()==48000 && result.channels()==2,
                "audio preserved");
        levels(input,out,dir,full,label);
        System.out.printf(Locale.ROOT,"%s FFMPEG: %s -> %s, %dx%d -> %dx%d, %.3f fps, %.3fs -> %.3fs, %d bytes%n",
                label,original.pixel(),result.pixel(),original.width(),original.height(),result.width(),result.height(),
                result.fps(),original.duration(),result.duration(),Files.size(out));
    }
    private static void realMedia(boolean longFixture) throws Exception {
        Path dir=Files.createTempDirectory("socialhub-pixel-format-");
        try {
            tall(dir,true,longFixture);
            tall(dir,false,false);
            Path input=dir.resolve("10bit.mp4"),out=dir.resolve("10bit-out.mp4");
            ffmpeg(input,Duration.ofSeconds(30),"-f","lavfi","-i","testsrc2=size=180x320:rate=30",
                    "-t","1","-vf","format=yuv420p10le","-c:v","libx264","-threads","2","-pix_fmt","yuv420p10le",
                    "-color_range","tv");
            check(CompanyThreadsLocalVideo.inspect(input).pixel().equals("yuv420p10le"),"10-bit SDR fixture");
            check(!CompanyThreadsLocalVideo.prepare(input,out,60),"10-bit re-encoded");
            check(CompanyThreadsLocalVideo.inspect(out).pixel().equals("yuv420p"),"10-bit strict output");
            System.out.println("10-bit SDR FFMPEG: yuv420p10le -> yuv420p");
        } finally {
            try(var files=Files.list(dir)){for(var f:files.toList())Files.deleteIfExists(f);}
            Files.deleteIfExists(dir);
        }
    }
    public static void main(String[] args) throws Exception {
        parser();
        if(CompanyThreadsLocalVideo.available()) realMedia(List.of(args).contains("--long-fixture"));
        else System.out.println("SKIP real FFmpeg: Linux binaries unavailable; run on an FFmpeg runtime before deploying.");
        System.out.println("PIXEL FORMAT RELIABILITY: "+checks+" checks PASS");
    }
}
