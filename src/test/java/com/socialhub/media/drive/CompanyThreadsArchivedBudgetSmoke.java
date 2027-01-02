package com.socialhub.media.drive;

import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded retry for a verified private original; synthetic FFmpeg only. */
public final class CompanyThreadsArchivedBudgetSmoke {
    private static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
    private static CompanyThreadsLocalVideo.Info info(double seconds,int width,int height,double fps){
        return new CompanyThreadsLocalVideo.Info(seconds,width,height,fps,"hevc","yuv420p","progressive","1:1",0,
                18_930_987,true,"aac",48000,2,317370);
    }
    public static void main(String[] args) throws Exception{
        check(CompanyThreadsLocalVideo.archivedEncodeBudget(info(262.028438,1920,1080,30000.0/1001),360,600)==600,"reported workload");
        check(CompanyThreadsLocalVideo.archivedEncodeBudget(info(20,1920,1080,30),360,600)==360,"small input normal budget");
        check(CompanyThreadsLocalVideo.archivedEncodeBudget(info(262,1920,1080,30),360,360)==360,"operator can disable extension");
        check(!CompanyThreadsLocalVideo.canCopy(info(262,1920,1080,30),630567509),"no unsupported HEVC copy");
        try{CompanyThreadsLocalVideo.archivedEncodeBudget(info(262,1920,1080,30),360,601);throw new AssertionError("unbounded ceiling");}
        catch(IllegalArgumentException expected){}
        if(!CompanyThreadsLocalVideo.available()){
            System.out.println("ARCHIVED BUDGET POLICY PASS; REAL FFMPEG SKIPPED");return;
        }
        Path dir=Files.createTempDirectory("archived-budget-");
        try{
            Path source=dir.resolve("original.mp4"),out=dir.resolve("output.mp4");
            CompanyThreadsLocalVideo.run(List.of("/usr/bin/ffmpeg","-hide_banner","-v","error","-nostdin","-y",
                    "-f","lavfi","-i","color=c=black:s=64x64:r=30","-t","262",
                    "-threads","1","-c:v","libx265","-x265-params","pools=1:frame-threads=1:log-level=error",
                    "-pix_fmt","yuv420p","-movflags","+faststart",source.toString()),
                    null,source,10_000_000,Duration.ofSeconds(90));
            var before=CompanyThreadsLocalVideo.inspect(source);
            check("hevc".equals(before.codec()),"real HEVC");
            byte[] original=Files.readAllBytes(source);
            AtomicInteger budget=new AtomicInteger();
            boolean copy=CompanyThreadsLocalVideo.prepareArchived(source,out,360,600,f->{throw new AssertionError("unexpected fallback");},budget::set);
            var after=CompanyThreadsLocalVideo.inspect(out);
            check(!copy && budget.get()==600,"extended bounded encode");
            check("h264".equals(after.codec()) && "yuv420p".equals(after.pixel()),"verified H264");
            check(Math.abs(after.duration()-before.duration())<0.05,"no duration loss");
            check(java.util.Arrays.equals(original,Files.readAllBytes(source)),"original preserved");
            System.out.println("ARCHIVED BUDGET: real 262s HEVC -> H264, original unchanged, budget 600s PASS");
        }finally{
            try(var files=Files.list(dir)){for(Path f:files.toList())Files.deleteIfExists(f);}
            Files.deleteIfExists(dir);
        }
    }
}
