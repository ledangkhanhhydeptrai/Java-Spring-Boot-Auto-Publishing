package com.socialhub.media.drive;

import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Actual synthetic FFmpeg fixtures and exact policy boundary, no customer media. */
public final class CompanyThreadsDurationPolicySmoke {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }
    private static void fixture(Path file,int seconds) throws Exception {
        CompanyThreadsLocalVideo.run(List.of("/usr/bin/ffmpeg","-hide_banner","-v","error","-nostdin","-y",
                "-f","lavfi","-i","color=c=black:s=64x64:r=24","-t",Integer.toString(seconds),
                "-c:v","libx264","-threads","1","-pix_fmt","yuv420p","-movflags","+faststart",
                file.toString()),null,file,10_000_000,Duration.ofSeconds(30));
    }
    public static void main(String[] args) throws Exception {
        var mapper=new ObjectMapper();
        String json="{\"format\":{\"duration\":%s},\"streams\":[{\"codec_type\":\"video\",\"codec_name\":\"h264\",\"width\":64,\"height\":64,\"avg_frame_rate\":\"24/1\",\"pix_fmt\":\"yuv420p\"}]}";
        check(CompanyThreadsLocalVideo.parse(mapper.readTree(json.formatted("300"))).duration()==300,"inclusive maximum");
        try {
            CompanyThreadsLocalVideo.parse(mapper.readTree(json.formatted("300.001")));
            throw new AssertionError("over limit accepted");
        } catch(CompanyThreadsLocalVideo.Rejected e) {
            check(e.reason==CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED && e.durationMs==300001,"exact typed duration");
        }
        check(CompanyThreadsLocalVideo.remainingEncodeBudget(Duration.ofSeconds(360),0,60_000_000_000L).equals(Duration.ofSeconds(300)),"shared budget deducts elapsed");
        check(CompanyThreadsLocalVideo.remainingEncodeBudget(Duration.ofSeconds(60),0,61_000_000_000L).isZero(),"no negative budget");
        if(!CompanyThreadsLocalVideo.available()) {
            System.out.println("DURATION POLICY PARSER PASS; REAL FFMPEG NOT AVAILABLE (SKIPPED)");
            return;
        }
        Path dir=Files.createTempDirectory("duration-policy-test-");
        try {
            Path allowed=dir.resolve("allowed.mp4"),tooLong=dir.resolve("too-long.mp4"),out=dir.resolve("out.mp4");
            fixture(allowed,300);fixture(tooLong,301);
            check(CompanyThreadsLocalVideo.inspect(allowed).duration()==300,"real 300s fixture");
            CompanyThreadsLocalVideo.prepare(allowed,out,60);
            check(CompanyThreadsLocalVideo.inspect(out).duration()==300,"real full-length output");
            Files.delete(out);
            try {
                CompanyThreadsLocalVideo.prepare(tooLong,out,60);
                throw new AssertionError("301s source accepted");
            } catch(CompanyThreadsLocalVideo.Rejected e) {
                check(e.reason==CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED && e.durationMs==301000,"real 301s rejection");
                check(!Files.exists(out),"never encoded or truncated");
            }
            System.out.println("V114.14 DURATION: REAL 300s full-length output, 301s rejected before encoding; numeric diagnostics and shared budget PASS");
        } finally {
            try(var files=Files.list(dir)){for(Path p:files.toList())Files.deleteIfExists(p);}
            Files.deleteIfExists(dir);
        }
    }
}
