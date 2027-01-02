package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Only server-owned, revision-verified MP4/MOV files. No network inputs or publish calls. */
final class CompanyThreadsLocalVideo {
    static final long MAX_OUTPUT = 250_000_000L;
    // Meta Threads Publishing API media specifications: inclusive 300 seconds.
    // Storage provider and byte budget are independent of this platform limit.
    static final int MAX_SECONDS = 300;
    static final int MAX_ENCODE_TIMEOUT_SECONDS = 360;
    static final int MAX_ARCHIVED_ENCODE_TIMEOUT_SECONDS = 600;
    static final String ENCODE_PRESET = "veryfast";
    private static final String EXPECTED_PIXEL_FORMAT = "yuv420p";
    private static final long MAX_PIXELS = 9_000_000L;
    private static final long MAX_PROBE = 256*1024L;
    private static final ObjectMapper JSON = new ObjectMapper();
    enum Reason { VIDEO_DURATION_EXCEEDED, VIDEO_UNSUPPORTED_STREAMS, VIDEO_UNSUPPORTED_DIMENSIONS }
    static final class Rejected extends IOException {
        final Reason reason;
        final long durationMs;
        Rejected(Reason reason) {this(reason,-1);}
        Rejected(Reason reason,long durationMs) {super(reason.name());this.reason=reason;this.durationMs=durationMs;}
    }
    enum Stage { INPUT_PROBE, ENCODE, OUTPUT_PROBE, OUTPUT_VERIFY }
    enum FailureCode { PROCESS_EXIT, PROCESS_TIMEOUT, ENCODE_TIMEOUT, OUTPUT_SIZE_LIMIT, PROCESS_START, INTERRUPTED, IO_OR_METADATA,
        OUTPUT_ASPECT_MISMATCH, OUTPUT_BYTES_INVALID, OUTPUT_VIDEO_CODEC, OUTPUT_PIXEL_FORMAT,
        OUTPUT_DIMENSIONS, OUTPUT_ROTATION, OUTPUT_FPS, OUTPUT_DURATION_LIMIT,
        OUTPUT_DURATION_MISMATCH, OUTPUT_AUDIO_PRESENCE, OUTPUT_AUDIO_FORMAT, OUTPUT_PROBE_REJECTED }
    /** Numeric diagnostics only; never include raw filenames, command arguments or provider output. */
    record ProcessMetrics(long elapsedMs, long outputBytes, long capBytes, long timeoutMs) {}
    private static final ProcessMetrics UNKNOWN_METRICS=new ProcessMetrics(-1,-1,-1,-1);
    static final class ProcessFailure extends IOException {
        final FailureCode code;
        final ProcessMetrics metrics;
        ProcessFailure(FailureCode code,ProcessMetrics metrics) {super(code.name());this.code=code;this.metrics=metrics;}
    }
    /** Fixed diagnostic vocabulary. Unknown or malicious probe text is not logged.
     * Do not alias full-range yuvj420p to yuv420p in the validator. */
    enum PixelFormat {
        YUV420P, YUVJ420P, YUV420P10LE, YUV420P10BE, YUV420P12LE, YUV420P12BE,
        YUV422P, YUVJ422P, YUV422P10LE, YUV444P, YUVJ444P, YUV444P10LE,
        NV12, NV21, P010LE, P010BE, RGB24, BGR24, RGBA, BGRA, GBRP, GBRP10LE,
        GRAY, YUVA420P, UNKNOWN, OTHER;
        static PixelFormat fromProbe(String pixel) {
            if(pixel==null || pixel.isBlank() || "unknown".equals(pixel) || "N/A".equals(pixel))
                return UNKNOWN;
            // Exact, case-sensitive map: the enum names are diagnostic labels only.
            return switch(pixel) {
                case "yuv420p" -> YUV420P;
                case "yuvj420p" -> YUVJ420P;
                case "yuv420p10le" -> YUV420P10LE;
                case "yuv420p10be" -> YUV420P10BE;
                case "yuv420p12le" -> YUV420P12LE;
                case "yuv420p12be" -> YUV420P12BE;
                case "yuv422p" -> YUV422P;
                case "yuvj422p" -> YUVJ422P;
                case "yuv422p10le" -> YUV422P10LE;
                case "yuv444p" -> YUV444P;
                case "yuvj444p" -> YUVJ444P;
                case "yuv444p10le" -> YUV444P10LE;
                case "nv12" -> NV12;
                case "nv21" -> NV21;
                case "p010le" -> P010LE;
                case "p010be" -> P010BE;
                case "rgb24" -> RGB24;
                case "bgr24" -> BGR24;
                case "rgba" -> RGBA;
                case "bgra" -> BGRA;
                case "gbrp" -> GBRP;
                case "gbrp10le" -> GBRP10LE;
                case "gray" -> GRAY;
                case "yuva420p" -> YUVA420P;
                default -> OTHER;
            };
        }
    }
    /** Numbers/booleans and allowlisted enums only: no raw probe strings or paths. */
    record VerificationDetails(boolean streamCopy, long inputDurationMs, long outputDurationMs,
                               long inputFpsMilli, long outputFpsMilli, int inputWidth, int inputHeight,
                               int outputWidth, int outputHeight, int inputRotation, int outputRotation,
                               boolean inputAudio, boolean outputAudio, int outputSampleRate, int outputChannels,
                               PixelFormat inputPixelFormat, PixelFormat outputPixelFormat,
                               PixelFormat expectedPixelFormat) {
        static VerificationDetails of(Info input, Info output, boolean copy) {
            return new VerificationDetails(copy,Math.round(input.duration()*1000),Math.round(output.duration()*1000),
                    Math.round(input.fps()*1000),Math.round(output.fps()*1000),input.width(),input.height(),
                    output.width(),output.height(),input.rotation(),output.rotation(),input.audio(),output.audio(),
                    output.sampleRate(),output.channels(),PixelFormat.fromProbe(input.pixel()),
                    PixelFormat.fromProbe(output.pixel()),PixelFormat.fromProbe(EXPECTED_PIXEL_FORMAT));
        }
    }
    static final class VerificationFailure extends IOException {
        final FailureCode code;
        final ProcessMetrics metrics;
        final VerificationDetails details;
        VerificationFailure(FailureCode code, ProcessMetrics metrics, VerificationDetails details) {
            super(code.name());this.code=code;this.metrics=metrics;this.details=details;
        }
    }
    static final class PreparationFailure extends IOException {
        final Stage stage;
        final FailureCode code;
        final ProcessMetrics metrics;
        final VerificationDetails verification;
        final Reason probeRejection;
        PreparationFailure(Stage stage, IOException cause) {
            super(stage.name(),cause);
            this.stage=stage;
            this.verification=cause instanceof VerificationFailure failure?failure.details:null;
            this.probeRejection=cause instanceof Rejected rejection?rejection.reason:null;
            if(cause instanceof VerificationFailure failure){
                this.code=failure.code;
                this.metrics=failure.metrics;
            }else if(cause instanceof Rejected){
                this.code=FailureCode.OUTPUT_PROBE_REJECTED;
                this.metrics=UNKNOWN_METRICS;
            }else if(cause instanceof ProcessFailure failure){
                this.code=stage==Stage.ENCODE && failure.code==FailureCode.PROCESS_TIMEOUT?FailureCode.ENCODE_TIMEOUT:failure.code;
                this.metrics=failure.metrics;
            }else{
                this.code=FailureCode.IO_OR_METADATA;
                this.metrics=UNKNOWN_METRICS;
            }
        }
    }
    record Info(double duration, int width, int height, double fps, String codec, String pixel,
                String field, String sar, int rotation, long videoBitrate, boolean audio,
                String audioCodec, int sampleRate, int channels, long audioBitrate) {}

    private CompanyThreadsLocalVideo() {}

    static boolean available(){
        // The Linux runtime image installs these packages at these paths.
        return Files.isExecutable(Path.of("/usr/bin/ffmpeg")) && Files.isExecutable(Path.of("/usr/bin/ffprobe"));
    }

    static Info inspect(Path input) throws IOException {
        return inspect(input,Duration.ofSeconds(30));
    }

    private static Info inspect(Path input,Duration budget) throws IOException {
        Path receipt=Files.createTempFile(input.getParent(),"probe-",".json");
        try {
            var cmd=List.of("/usr/bin/ffprobe","-v","error","-max_alloc","134217728",
                    "-protocol_whitelist","file,pipe","-f","mov","-enable_drefs","0","-use_absolute_path","0",
                    "-show_entries","format=duration:stream=codec_type,codec_name,width,height,avg_frame_rate,pix_fmt,field_order,sample_aspect_ratio,bit_rate,sample_rate,channels,color_transfer:stream_disposition=attached_pic:stream_side_data=rotation",
                    "-of","json",input.toString());
            run(cmd,receipt,receipt,MAX_PROBE,budget.compareTo(Duration.ofSeconds(30))>0?Duration.ofSeconds(30):budget);
            return parse(JSON.readTree(receipt.toFile()));
        } finally {Files.deleteIfExists(receipt);}
    }

    static Info parse(JsonNode doc) throws IOException {
        if(doc==null) throw new IOException("Missing probe receipt");
        double duration=doc.path("format").path("duration").asDouble(-1);
        if(!Double.isFinite(duration)||duration<=0) throw new IOException("Unknown video duration");
        if(duration>MAX_SECONDS) throw new Rejected(Reason.VIDEO_DURATION_EXCEEDED,(long)Math.ceil(duration*1000));
        JsonNode video=null,audio=null;
        for(var stream:doc.path("streams")){
            switch(stream.path("codec_type").asText()){
                case "video" -> {
                    if(video!=null || stream.path("disposition").path("attached_pic").asInt()!=0)
                        throw new Rejected(Reason.VIDEO_UNSUPPORTED_STREAMS);
                    video=stream;
                }
                case "audio" -> {if(audio!=null) throw new Rejected(Reason.VIDEO_UNSUPPORTED_STREAMS);audio=stream;}
                case "subtitle","attachment" -> throw new Rejected(Reason.VIDEO_UNSUPPORTED_STREAMS);
                default -> { /* Container metadata/data tracks are not display media. */ }
            }
        }
        if(video==null || "smpte2084".equals(video.path("color_transfer").asText())
                || "arib-std-b67".equals(video.path("color_transfer").asText()))
            throw new Rejected(Reason.VIDEO_UNSUPPORTED_STREAMS);
        int w=video.path("width").asInt(),h=video.path("height").asInt();
        String sar=video.path("sample_aspect_ratio").asText("");
        if(w<2||h<2||w>4096||h>4096||(long)w*h>MAX_PIXELS
                || (double)w/h<0.1 || (double)w/h>10
                || !("1:1".equals(sar)||"0:1".equals(sar)||"N/A".equals(sar)||sar.isBlank()))
            throw new Rejected(Reason.VIDEO_UNSUPPORTED_DIMENSIONS);
        double fps=rate(video.path("avg_frame_rate").asText(""));
        if(!Double.isFinite(fps)||fps<=0||fps>120) throw new Rejected(Reason.VIDEO_UNSUPPORTED_STREAMS);
        int rotation=0;
        for(var side:video.path("side_data_list")) if(side.has("rotation")) rotation=side.path("rotation").asInt();
        if(rotation%90!=0) throw new Rejected(Reason.VIDEO_UNSUPPORTED_DIMENSIONS);
        return new Info(duration,w,h,fps,video.path("codec_name").asText(),video.path("pix_fmt").asText(),
                video.path("field_order").asText(),sar,rotation,video.path("bit_rate").asLong(-1),audio!=null,
                audio==null?"":audio.path("codec_name").asText(),audio==null?0:audio.path("sample_rate").asInt(),
                audio==null?0:audio.path("channels").asInt(),audio==null?0:audio.path("bit_rate").asLong(-1));
    }

    private static double rate(String s){
        try {String[] p=s.split("/"); return p.length==2?Double.parseDouble(p[0])/Double.parseDouble(p[1]):Double.parseDouble(s);}
        catch(RuntimeException ex){return -1;}
    }

    // A compliant small source is remuxed, not re-encoded. Unknown parameters choose the encoder.
    static boolean canCopy(Info v,long bytes){
        return bytes<=MAX_OUTPUT-1_000_000 && "h264".equals(v.codec()) && EXPECTED_PIXEL_FORMAT.equals(v.pixel())
                && "progressive".equals(v.field()) && v.width()<=1920 && v.height()<=1920
                && v.width()%2==0 && v.height()%2==0 && v.rotation()==0 && v.fps()>=23 && v.fps()<=60
                && v.videoBitrate()>0 && v.videoBitrate()<=100_000_000
                && (!v.audio()||("aac".equals(v.audioCodec())&&v.sampleRate()>0&&v.sampleRate()<=48000
                    && v.channels()>=1&&v.channels()<=2&&v.audioBitrate()>0&&v.audioBitrate()<=128_000));
    }

    static Duration encodeTimeout(int seconds){
        // The discovery worker has a finite lease and shares capacity with other brands.
        // A shorter operational deadline is allowed; never extend the V114.4 ceiling here.
        if(seconds<60 || seconds>MAX_ENCODE_TIMEOUT_SECONDS)
            throw new IllegalArgumentException("Threads local video encode timeout must be 60..360 seconds");
        return Duration.ofSeconds(seconds);
    }

    // Longer local retries are allowed only for an already verified private original.
    // The configured ceiling is independent of duration and output byte limits.
    static int archivedEncodeBudget(Info input, int normal, int ceiling) {
        encodeTimeout(normal);
        if (ceiling < 60 || ceiling > MAX_ARCHIVED_ENCODE_TIMEOUT_SECONDS)
            throw new IllegalArgumentException("Archived video encode timeout must be 60..600 seconds");
        double workload = input.duration() * Math.max(1.0, (double) input.width() * input.height() / 2_073_600)
                * Math.max(1.0, input.fps() / 30.0);
        return Math.max(normal, Math.min(ceiling, (int)Math.ceil(workload * 2.5)));
    }

    static boolean prepare(Path input,Path output) throws IOException {
        return prepare(input,output,MAX_ENCODE_TIMEOUT_SECONDS);
    }

    static boolean prepare(Path input,Path output,int timeoutSeconds) throws IOException {
        return prepare(input,output,timeoutSeconds,failure->{});
    }

    /**
     * One original-file re-encode at most, only after a typed duration verification
     * failure on an otherwise completed remux. The second encode shares the first
     * encode's wall-clock budget (including time spent probing that first output).
     * No retry on I/O, process, probe, interruption or other validation failures.
     */
    static boolean prepare(Path input,Path output,int timeoutSeconds,
                           Consumer<VerificationFailure> onFallback) throws IOException {
        return prepareInternal(input,output,timeoutSeconds,timeoutSeconds,onFallback,seconds->{});
    }

    static boolean prepareArchived(Path input,Path output,int timeoutSeconds,int archivedCeiling,
                                   Consumer<VerificationFailure> onFallback,Consumer<Integer> onBudget) throws IOException {
        if(archivedCeiling<60 || archivedCeiling>MAX_ARCHIVED_ENCODE_TIMEOUT_SECONDS)
            throw new IllegalArgumentException("Archived video encode timeout must be 60..600 seconds");
        return prepareInternal(input,output,timeoutSeconds,archivedCeiling,onFallback,onBudget);
    }

    private static boolean prepareInternal(Path input,Path output,int timeoutSeconds,int archivedCeiling,
                                           Consumer<VerificationFailure> onFallback,Consumer<Integer> onBudget) throws IOException {
        Duration timeout=encodeTimeout(timeoutSeconds);
        long start=System.nanoTime();
        Info original;
        boolean copy;
        try {
            original=inspect(input,requireRemaining(timeout,start));
            copy=canCopy(original,Files.size(input));
            // Keep the normal remux deadline. No additional deadline after fallback.
            if(!copy && archivedCeiling>timeoutSeconds)
                timeout=Duration.ofSeconds(archivedEncodeBudget(original,timeoutSeconds,archivedCeiling));
            onBudget.accept(Math.toIntExact(timeout.toSeconds()));
        } catch(Rejected ex) {
            throw ex;
        } catch(IOException ex) {
            throw new PreparationFailure(Stage.INPUT_PROBE,ex);
        }
        try {
            prepareAttempt(input,output,original,copy,requireRemaining(timeout,start));
            return copy;
        } catch(ProcessFailure exhausted) {
            throw new PreparationFailure(Stage.ENCODE,exhausted);
        } catch(PreparationFailure ex) {
            if(!copy || ex.stage!=Stage.OUTPUT_VERIFY || ex.code!=FailureCode.OUTPUT_DURATION_MISMATCH
                    || !(ex.getCause() instanceof VerificationFailure failure)
                    || Thread.currentThread().isInterrupted()) throw ex;
            Duration remaining=remainingEncodeBudget(timeout,start,System.nanoTime());
            if(remaining.isZero()) throw ex;
            onFallback.accept(failure);
            try {
                // Do not leave the rejected remux at the target or count its bytes
                // toward the second attempt's output cap.
                Files.delete(output);
            } catch(IOException cleanup) {
                throw new PreparationFailure(Stage.ENCODE,cleanup);
            }
            remaining=remainingEncodeBudget(timeout,start,System.nanoTime());
            if(remaining.isZero() || Thread.currentThread().isInterrupted()) throw ex;
            try {
                prepareAttempt(input,output,original,false,remaining);
                return false;
            } catch(PreparationFailure retry) {
                retry.addSuppressed(ex);
                throw retry;
            }
        }
    }

    static Duration remainingEncodeBudget(Duration timeout,long start,long now) {
        return Duration.ofNanos(Math.max(0,timeout.toNanos()-(now-start)));
    }

    private static Duration requireRemaining(Duration timeout,long start) throws ProcessFailure {
        Duration remaining=remainingEncodeBudget(timeout,start,System.nanoTime());
        if(remaining.isZero()) throw processFailure(FailureCode.PROCESS_TIMEOUT,start,-1,MAX_OUTPUT,timeout);
        return remaining;
    }

    private static void prepareAttempt(Path input,Path output,Info original,boolean copy,Duration timeout)
            throws PreparationFailure {
        Stage stage=Stage.ENCODE;
        long start=System.nanoTime();
        try {
            var cmd=new ArrayList<>(List.of("/usr/bin/ffmpeg","-hide_banner","-nostdin","-v","error","-xerror","-y",
                    "-max_alloc","134217728","-threads","2","-filter_threads","1",
                    "-protocol_whitelist","file,pipe","-f","mov","-enable_drefs","0","-use_absolute_path","0",
                    "-i",input.toString(),"-map","0:v:0","-map","0:a:0?","-map_metadata","-1","-map_chapters","-1"));
            if(copy) cmd.addAll(List.of("-c","copy"));
            else {
                // Full-range H.264 can probe as yuvj420p even with -pix_fmt yuv420p.
                // Scale performs the range conversion (input range auto-detected),
                // rather than simply retagging full-range samples as limited-range.
                String filter="scale=w='min(1920,iw)':h='min(1920,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2:flags=lanczos:out_range=tv,setsar=1,format="+EXPECTED_PIXEL_FORMAT;
                if(!"progressive".equals(original.field())) filter="bwdif=mode=send_frame:deint=interlaced,"+filter;
                if(original.fps()<23) filter+=",fps=30";
                if(original.fps()>60) filter+=",fps=60";
                cmd.addAll(List.of("-vf",filter,"-c:v","libx264","-preset",ENCODE_PRESET,"-crf","19","-maxrate","6M",
                        "-bufsize","12M","-pix_fmt",EXPECTED_PIXEL_FORMAT,"-color_range","tv","-threads","2","-flags","+cgop",
                        "-x264-params","open-gop=0:rc-lookahead=20","-g","120","-c:a","aac","-b:a","128k","-ar","48000","-ac",Integer.toString(Math.max(1,Math.min(2,original.channels())))));
            }
            cmd.addAll(List.of("-movflags","+faststart","-use_editlist","0","-f","mp4",output.toString()));
            run(cmd,null,output,MAX_OUTPUT,timeout);
            long bytes=Files.size(output);
            stage=Stage.OUTPUT_PROBE;
            var result=inspect(output,requireRemaining(timeout,start));
            stage=Stage.OUTPUT_VERIFY;
            verifyOutput(original,result,bytes,copy,new ProcessMetrics(
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),bytes,MAX_OUTPUT,timeout.toMillis()));
        } catch(IOException ex) {
            // An output probe rejection concerns the generated artifact, not the
            // verified source. Do not permanently cache it as a rejected input.
            throw new PreparationFailure(stage,ex);
        }
    }

    static void verifyOutput(Info original,Info result,long bytes,boolean copy,ProcessMetrics metrics)
            throws VerificationFailure {
        double intended=original.rotation()%180==0?(double)original.width()/original.height():(double)original.height()/original.width();
        double actual=(double)result.width()/result.height();
        FailureCode code=null;
        // Same predicates and thresholds as V114.10; all must pass.
        if(Math.abs(actual/intended-1)>0.02) code=FailureCode.OUTPUT_ASPECT_MISMATCH;
        else if(bytes<12||bytes>MAX_OUTPUT) code=FailureCode.OUTPUT_BYTES_INVALID;
        else if(!"h264".equals(result.codec())) code=FailureCode.OUTPUT_VIDEO_CODEC;
        else if(!EXPECTED_PIXEL_FORMAT.equals(result.pixel())) code=FailureCode.OUTPUT_PIXEL_FORMAT;
        else if(result.width()>1920||result.height()>1920) code=FailureCode.OUTPUT_DIMENSIONS;
        else if(result.rotation()!=0) code=FailureCode.OUTPUT_ROTATION;
        else if(result.fps()<23||result.fps()>60) code=FailureCode.OUTPUT_FPS;
        else if(result.duration()>MAX_SECONDS) code=FailureCode.OUTPUT_DURATION_LIMIT;
        else if(original.audio()!=result.audio()) code=FailureCode.OUTPUT_AUDIO_PRESENCE;
        else if(result.audio()&&(!"aac".equals(result.audioCodec())||result.sampleRate()>48000||result.channels()>2))
            code=FailureCode.OUTPUT_AUDIO_FORMAT;
        // Only allow the duration fallback if all other verification checks passed.
        else if(Math.abs(original.duration()-result.duration())>0.25) code=FailureCode.OUTPUT_DURATION_MISMATCH;
        if(code!=null) throw new VerificationFailure(code,metrics,VerificationDetails.of(original,result,copy));
    }

    private static long observedBytes(Path path) throws IOException {
        try {return Files.size(path);}
        catch(java.nio.file.NoSuchFileException ex){return -1;}
    }

    private static ProcessFailure processFailure(FailureCode code,long start,long bytes,long cap,Duration timeout){
        return new ProcessFailure(code,new ProcessMetrics(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),
                bytes,cap,timeout.toMillis()));
    }

    /** Bounded process, no raw provider or file-name logs, kill on interruption/timeout.
     * Package-private for deterministic process-limit regression tests. */
    static void run(List<String> command,Path stdout,Path sizePath,long cap,Duration timeout) throws IOException {
        if(cap<=0 || timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("Invalid process budget");
        var pb=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.redirectOutput(stdout==null?ProcessBuilder.Redirect.DISCARD:ProcessBuilder.Redirect.to(stdout.toFile()));
        long start=System.nanoTime();
        Process p;
        try {p=pb.start();}
        catch(IOException ex){throw processFailure(FailureCode.PROCESS_START,start,-1,cap,timeout);}
        long bytes=-1;
        try {
            p.getOutputStream().close();
            long budget=timeout.toNanos();
            while(true){
                bytes=observedBytes(sizePath);
                if(bytes>cap) throw processFailure(FailureCode.OUTPUT_SIZE_LIMIT,start,bytes,cap,timeout);
                long remaining=budget-(System.nanoTime()-start);
                if(remaining<=0) throw processFailure(FailureCode.PROCESS_TIMEOUT,start,bytes,cap,timeout);
                if(!p.waitFor(Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(200)),TimeUnit.NANOSECONDS)) continue;
                // Check the cap again after exit, including a fast writer that exceeded it
                // between polling ticks. Never select an oversized or truncated asset.
                bytes=observedBytes(sizePath);
                if(bytes>cap) throw processFailure(FailureCode.OUTPUT_SIZE_LIMIT,start,bytes,cap,timeout);
                if(p.exitValue()!=0) throw processFailure(FailureCode.PROCESS_EXIT,start,bytes,cap,timeout);
                if(bytes<0) throw new IOException("Missing process output");
                return;
            }
        }catch(InterruptedException ex){
            Thread.currentThread().interrupt();
            throw processFailure(FailureCode.INTERRUPTED,start,bytes,cap,timeout);
        }finally {
            if(p.isAlive()){
                p.destroyForcibly();
                try{p.waitFor(5,TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}
            }
        }
    }
}
