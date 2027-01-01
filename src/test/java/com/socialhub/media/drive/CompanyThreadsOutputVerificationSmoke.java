package com.socialhub.media.drive;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.FailureCode;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.Info;
import com.socialhub.media.drive.CompanyThreadsLocalVideo.ProcessMetrics;

/** No company media, network, credentials, Cloudinary or database required. */
public final class CompanyThreadsOutputVerificationSmoke {
    private static int checks;
    private static void check(boolean condition,String message) {
        if(!condition) throw new AssertionError(message);
        checks++;
    }
    private static Info info(double duration,int w,int h,double fps,String codec,String pixel,int rotation,
                             boolean audio,String audioCodec,int sampleRate,int channels) {
        return new Info(duration,w,h,fps,codec,pixel,"progressive","1:1",rotation,100000,
                audio,audioCodec,sampleRate,channels,audio?64000:0);
    }
    private static Info good(double time) {return info(time,128,96,30,"h264","yuv420p",0,false,"",0,0);}
    private static void reject(Info input,Info output,long bytes,FailureCode code) throws Exception {
        var metrics=new ProcessMetrics(42,bytes,CompanyThreadsLocalVideo.MAX_OUTPUT,60000);
        try {
            CompanyThreadsLocalVideo.verifyOutput(input,output,bytes,true,metrics);
            throw new AssertionError("accepted "+code);
        } catch(CompanyThreadsLocalVideo.VerificationFailure ex) {
            check(ex.code==code,"expected "+code+" got "+ex.code);
            var wrapped=new CompanyThreadsLocalVideo.PreparationFailure(CompanyThreadsLocalVideo.Stage.OUTPUT_VERIFY,ex);
            check(wrapped.code==code && wrapped.metrics.equals(metrics) && wrapped.verification.streamCopy(),
                    "typed failure survives wrapping");
            check(wrapped.verification.outputDurationMs()==Math.round(output.duration()*1000),"duration diagnostic");
            check(wrapped.verification.outputWidth()==output.width(),"dimension diagnostic");
        }
    }
    private static void rules() throws Exception {
        var in=good(2.0);
        reject(in,info(2,128,128,30,"h264","yuv420p",0,false,"",0,0),100,FailureCode.OUTPUT_ASPECT_MISMATCH);
        reject(in,in,11,FailureCode.OUTPUT_BYTES_INVALID);
        reject(in,in,CompanyThreadsLocalVideo.MAX_OUTPUT+1,FailureCode.OUTPUT_BYTES_INVALID);
        reject(in,info(2,128,96,30,"mpeg4","yuv420p",0,false,"",0,0),100,FailureCode.OUTPUT_VIDEO_CODEC);
        reject(in,info(2,128,96,30,"h264","yuv444p",0,false,"",0,0),100,FailureCode.OUTPUT_PIXEL_FORMAT);
        reject(in,info(2,2048,1536,30,"h264","yuv420p",0,false,"",0,0),100,FailureCode.OUTPUT_DIMENSIONS);
        reject(in,info(2,128,96,30,"h264","yuv420p",90,false,"",0,0),100,FailureCode.OUTPUT_ROTATION);
        reject(in,info(2,128,96,22,"h264","yuv420p",0,false,"",0,0),100,FailureCode.OUTPUT_FPS);
        reject(in,good(301),100,FailureCode.OUTPUT_DURATION_LIMIT);
        reject(in,good(1.749),100,FailureCode.OUTPUT_DURATION_MISMATCH);
        reject(in,good(2.251),100,FailureCode.OUTPUT_DURATION_MISMATCH);
        var audio=info(2,128,96,30,"h264","yuv420p",0,true,"aac",48000,2);
        reject(audio,in,100,FailureCode.OUTPUT_AUDIO_PRESENCE);
        reject(audio,info(2,128,96,30,"h264","yuv420p",0,true,"aac",96000,2),100,FailureCode.OUTPUT_AUDIO_FORMAT);
        reject(audio,info(2,128,96,30,"h264","yuv420p",0,true,"mp3",48000,2),100,FailureCode.OUTPUT_AUDIO_FORMAT);
        reject(audio,info(2,128,96,30,"h264","yuv420p",0,true,"aac",48000,3),100,FailureCode.OUTPUT_AUDIO_FORMAT);
        reject(in,info(3,128,96,22,"h264","yuv420p",0,false,"",0,0),100,FailureCode.OUTPUT_FPS);
        CompanyThreadsLocalVideo.verifyOutput(in,good(2.25),12,true,new ProcessMetrics(1,12,250000000,60000));checks++;
        CompanyThreadsLocalVideo.verifyOutput(in,good(1.75),250000000,false,new ProcessMetrics(1,250000000,250000000,60000));checks++;
        check(CompanyThreadsLocalVideo.remainingEncodeBudget(Duration.ofSeconds(60),0,TimeUnit.SECONDS.toNanos(17))
                .equals(Duration.ofSeconds(43)),"shared budget");
        check(CompanyThreadsLocalVideo.remainingEncodeBudget(Duration.ofSeconds(60),0,TimeUnit.SECONDS.toNanos(61)).isZero(),"expired budget");
        var rejected=new CompanyThreadsLocalVideo.Rejected(CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED);
        var outputRejected=new CompanyThreadsLocalVideo.PreparationFailure(CompanyThreadsLocalVideo.Stage.OUTPUT_PROBE,rejected);
        check(outputRejected.code==FailureCode.OUTPUT_PROBE_REJECTED && outputRejected.probeRejection==rejected.reason,
                "output rejection is not cached as invalid input");
    }
    private static void ffmpeg(Path output,String... args) throws Exception {
        var command=new ArrayList<>(List.of("/usr/bin/ffmpeg","-hide_banner","-v","error","-nostdin","-y"));
        command.addAll(List.of(args)); command.add(output.toString());
        CompanyThreadsLocalVideo.run(command,null,output,16*1024*1024,Duration.ofSeconds(30));
    }
    private static void realMedia() throws Exception {
        Path dir=Files.createTempDirectory("socialhub-output-verification-");
        try {
            Path good=dir.resolve("source.mp4"),trimmed=dir.resolve("edit-list.mp4"),
                    remux=dir.resolve("bad-remux.mp4"),output=dir.resolve("prepared.mp4");
            ffmpeg(good,"-f","lavfi","-i","testsrc2=size=128x96:rate=30","-t","3",
                    "-c:v","libx264","-threads","2","-g","90","-pix_fmt","yuv420p");
            // Creates the original asset's edit list. Production preparation never uses -ss or -t.
            ffmpeg(trimmed,"-ss","0.7","-i",good.toString(),"-c","copy");
            var original=CompanyThreadsLocalVideo.inspect(trimmed);
            check(CompanyThreadsLocalVideo.canCopy(original,Files.size(trimmed)),"fixture must select stream copy");
            ffmpeg(remux,"-i",trimmed.toString(),"-map","0:v:0","-map","0:a:0?","-c","copy",
                   "-movflags","+faststart","-use_editlist","0","-f","mp4");
            var bad=CompanyThreadsLocalVideo.inspect(remux);
            check(Math.abs(original.duration()-bad.duration())>0.25,"real edit-list mismatch");
            reject(original,bad,Files.size(remux),FailureCode.OUTPUT_DURATION_MISMATCH);
            var notices=new ArrayList<CompanyThreadsLocalVideo.VerificationFailure>();
            check(!CompanyThreadsLocalVideo.prepare(trimmed,output,60,notices::add),"real fallback re-encoded");
            check(notices.size()==1 && notices.get(0).code==FailureCode.OUTPUT_DURATION_MISMATCH,"one typed fallback");
            var prepared=CompanyThreadsLocalVideo.inspect(output);
            check(Math.abs(original.duration()-prepared.duration())<=0.25,"full original presentation duration");
            check(prepared.width()==original.width() && prepared.height()==original.height() &&
                    prepared.audio()==original.audio() && prepared.fps()==original.fps(),"media shape retained");
            check(CompanyThreadsLocalVideo.prepare(good,dir.resolve("good-remux.mp4"),60,
                    failure->{throw new AssertionError("good copy retried");}),"good copy unchanged");
            Path av=dir.resolve("av.mp4"),avTrimmed=dir.resolve("av-edit-list.mp4"),avPrepared=dir.resolve("av-prepared.mp4");
            ffmpeg(av,"-f","lavfi","-i","testsrc2=size=128x96:rate=30","-f","lavfi","-i",
                    "sine=frequency=440:sample_rate=48000","-t","3","-c:v","libx264","-threads","2",
                    "-g","90","-pix_fmt","yuv420p","-c:a","aac","-b:a","64k");
            ffmpeg(avTrimmed,"-ss","0.7","-i",av.toString(),"-c","copy");
            var avOriginal=CompanyThreadsLocalVideo.inspect(avTrimmed);
            check(CompanyThreadsLocalVideo.canCopy(avOriginal,Files.size(avTrimmed)),"AAC fixture selects remux");
            notices.clear();
            check(!CompanyThreadsLocalVideo.prepare(avTrimmed,avPrepared,60,notices::add),"AAC fallback re-encoded");
            var avResult=CompanyThreadsLocalVideo.inspect(avPrepared);
            check(notices.size()==1 && notices.get(0).details.inputAudio(),"typed AAC fallback");
            check(avResult.audio() && "aac".equals(avResult.audioCodec()) && avResult.sampleRate()==48000
                    && avResult.channels()==1 && Math.abs(avOriginal.duration()-avResult.duration())<=0.25,
                    "AAC and duration retained");
            System.out.printf(java.util.Locale.ROOT,"REAL FFMPEG AAC EDIT LIST: input=%.3fs remux=%.3fs fallback=%.3fs%n",
                    avOriginal.duration(),notices.get(0).details.outputDurationMs()/1000.0,avResult.duration());
            notices.clear();
            try {
                CompanyThreadsLocalVideo.prepare(trimmed,dir.resolve("interrupt-out.mp4"),60,failure->{
                    notices.add(failure);Thread.currentThread().interrupt();
                });
                throw new AssertionError("interrupted fallback accepted");
            } catch(CompanyThreadsLocalVideo.PreparationFailure ex) {
                check(ex.code==FailureCode.OUTPUT_DURATION_MISMATCH && notices.size()==1 &&
                        Thread.currentThread().isInterrupted(),"no encode after interruption");
            } finally {
                Thread.interrupted();
            }
            Path failureInput=dir.resolve("retry-fail.mp4");
            Files.copy(trimmed,failureInput);
            notices.clear();
            try {
                CompanyThreadsLocalVideo.prepare(failureInput,dir.resolve("retry-fail-out.mp4"),60,failure->{
                    notices.add(failure);
                    try{Files.delete(failureInput);}catch(java.io.IOException ex){throw new AssertionError(ex);}
                });
                throw new AssertionError("failed second encode accepted");
            } catch(CompanyThreadsLocalVideo.PreparationFailure ex) {
                check(ex.stage==CompanyThreadsLocalVideo.Stage.ENCODE && ex.code==FailureCode.PROCESS_EXIT,
                        "failed second attempt remains closed");
                check(notices.size()==1 && ex.getSuppressed().length==1,"no third retry");
            }
            notices.clear();
            try{
                CompanyThreadsLocalVideo.prepare(good,dir.resolve("not-existing/out.mp4"),60,notices::add);
                throw new AssertionError("process exit accepted");
            }catch(CompanyThreadsLocalVideo.PreparationFailure ex){
                check(ex.code==FailureCode.PROCESS_EXIT && notices.isEmpty(),"no retry on process failure");
            }
            System.out.printf(java.util.Locale.ROOT,"REAL FFMPEG EDIT LIST: input=%.3fs remux=%.3fs fallback=%.3fs%n",
                    original.duration(),bad.duration(),prepared.duration());
        }finally {
            try(var files=Files.list(dir)){for(var f:files.toList())Files.deleteIfExists(f);}
            Files.deleteIfExists(dir);
        }
    }
    public static void main(String[] args) throws Exception {
        rules();
        if(CompanyThreadsLocalVideo.available()) realMedia();
        else System.out.println("SKIP real FFmpeg: Linux binaries unavailable; run on FFmpeg runtime before deploying");
        System.out.println("OUTPUT VERIFICATION: "+checks+" checks PASS");
    }
}
