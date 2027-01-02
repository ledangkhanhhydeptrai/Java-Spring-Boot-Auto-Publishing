package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** Local still-only HEIF decoding. Never replace the archived Drive original.
 * libheif handles iPhone grid/rotation; FFmpeg fallback is deliberately single
 * primary HEVC item only, not a tile, thumbnail or animated sequence. */
final class CompanyThreadsHeifDecoder {
    private static final Path HEIF = Path.of("/usr/bin/heif-convert");
    private static final Path PRLIMIT = Path.of("/usr/bin/prlimit");
    private static final long PNG_CAP = CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX;
    private static final long PIXELS = 24_000_000L;
    private static final ObjectMapper JSON = new ObjectMapper();
    private CompanyThreadsHeifDecoder() {}
    static boolean supports(String mime) {
        return "image/heic".equals(mime) || "image/heif".equals(mime);
    }

    static byte[] prepare(byte[] original, String mime, int dimension, long target) throws IOException {
        if (!supports(mime) || original.length > CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX
                || !DriveImageFormats.valid(mime, original))
            throw rejected(CompanyThreadsImageOptimizer.Rejection.UNSUPPORTED_INPUT);
        Path dir = Files.createTempDirectory("socialhub-heif-");
        try {
            Path input = dir.resolve("original.heic"), output = dir.resolve("decoded.png");
            Files.write(input, original);
            if (Files.isExecutable(HEIF) && Files.isExecutable(PRLIMIT)) {
                // libheif applies the primary image's grid and orientation transforms.
                // Its security limits remain enabled. OS caps bound native allocation,
                // output and CPU even for malformed input; reject multiple renderings.
                runLibheif(dir, input, output, HEIF, PRLIMIT);
            } else {
                if (!singlePrimaryHevc(original) || !CompanyThreadsLocalVideo.available())
                    throw rejected(CompanyThreadsImageOptimizer.Rejection.NO_DECODER);
                decodeSingle(input, output, dir.resolve("probe.json"));
            }
            if (!Files.isRegularFile(output) || Files.size(output) < 1 || Files.size(output) > PNG_CAP)
                throw rejected(CompanyThreadsImageOptimizer.Rejection.PIXEL_LIMIT);
            byte[] png = Files.readAllBytes(output);
            if (!"image/png".equals(DriveMediaPlan.jpegOrPngSignature(png)))
                throw rejected(CompanyThreadsImageOptimizer.Rejection.MIME_MISMATCH);
            try (var stream = new MemoryCacheImageInputStream(new java.io.ByteArrayInputStream(png))) {
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw rejected(CompanyThreadsImageOptimizer.Rejection.NO_DECODER);
                var reader = readers.next();
                try {
                    reader.setInput(stream, true, true);
                    checkPixels(reader.getWidth(0), reader.getHeight(0));
                } finally { reader.dispose(); }
            }
            return CompanyThreadsImageOptimizer.prepareLarge(png, "image/png", dimension, target);
        } finally {
            try (var entries = Files.list(dir)) {
                for (Path path : entries.toList()) Files.deleteIfExists(path);
            } finally { Files.deleteIfExists(dir); }
        }
    }

    private static CompanyThreadsImageOptimizer.Rejected rejected(CompanyThreadsImageOptimizer.Rejection reason) {
        return new CompanyThreadsImageOptimizer.Rejected(reason);
    }

    private static void checkPixels(int width, int height) throws IOException {
        if (width < 1 || height < 1 || (long)width * height > PIXELS)
            throw rejected(CompanyThreadsImageOptimizer.Rejection.PIXEL_LIMIT);
    }
    // Package-private to exercise the real native decoder without changing the
    // production path or allowing request-controlled executable names.
    static void runLibheif(Path dir, Path input, Path output, Path decoder, Path prlimit) throws IOException {
        var cmd = List.of(prlimit.toString(), "--as=1207959552", "--fsize="+PNG_CAP,
                "--cpu=30", "--", decoder.toString(), input.toString(), output.toString());
        var process = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        try {
            process.getOutputStream().close();
            while (true) {
                // A single primary rendering is expected. Do not accept numbered
                // results from image collections or unrequested auxiliary images.
                try (var entries = Files.list(dir)) {
                    for (Path file : entries.toList()) {
                        if (!file.equals(input) && !file.equals(output))
                            throw rejected(CompanyThreadsImageOptimizer.Rejection.UNSUPPORTED_INPUT);
                        if (file.equals(output) && Files.size(file) > PNG_CAP)
                            throw rejected(CompanyThreadsImageOptimizer.Rejection.PIXEL_LIMIT);
                    }
                }
                if (System.nanoTime() >= deadline) throw new IOException("HEIF decode timeout");
                if (process.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    if (process.exitValue() != 0)
                        throw rejected(CompanyThreadsImageOptimizer.Rejection.NO_DECODER);
                    try (var entries = Files.list(dir)) {
                        if (entries.count() != 2 || !Files.isRegularFile(output))
                            throw rejected(CompanyThreadsImageOptimizer.Rejection.UNSUPPORTED_INPUT);
                    }
                    return;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("HEIF decode interrupted", ex);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try { process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private static void decodeSingle(Path input, Path output, Path probe) throws IOException {
        var options = List.of("-max_alloc","134217728","-protocol_whitelist","file,pipe",
                "-f","mov","-enable_drefs","0","-use_absolute_path","0");
        var inspect = new ArrayList<>(List.of("/usr/bin/ffprobe","-v","error"));
        inspect.addAll(options);
        inspect.addAll(List.of("-show_streams","-show_format","-of","json",input.toString()));
        CompanyThreadsLocalVideo.run(inspect,probe,probe,256*1024,Duration.ofSeconds(15));
        var receipt = JSON.readTree(probe.toFile());
        var streams = receipt.path("streams");
        if (!streams.isArray() || streams.size()!=1 || receipt.path("stream_groups").size()!=0)
            throw rejected(CompanyThreadsImageOptimizer.Rejection.UNSUPPORTED_INPUT);
        var stream = streams.get(0);
        if (!"video".equals(stream.path("codec_type").asText()) || !"hevc".equals(stream.path("codec_name").asText())
                || !"1".equals(stream.path("nb_frames").asText())
                || stream.path("disposition").path("default").asInt()!=1
                || receipt.path("format").has("duration"))
            throw rejected(CompanyThreadsImageOptimizer.Rejection.UNSUPPORTED_INPUT);
        checkPixels(stream.path("width").asInt(),stream.path("height").asInt());
        var cmd = new ArrayList<>(List.of("/usr/bin/ffmpeg","-hide_banner","-nostdin","-v","error","-xerror","-y"));
        cmd.addAll(options);
        cmd.addAll(List.of("-threads","1","-max_pixels",Long.toString(PIXELS),"-i",input.toString(),
                "-map","0:v:0","-frames:v","1","-an","-sn","-dn","-map_metadata","-1",
                "-filter_threads","1","-c:v","png","-threads","1","-f","image2","-update","1",output.toString()));
        CompanyThreadsLocalVideo.run(cmd,null,output,PNG_CAP,Duration.ofSeconds(30));
    }

    // Minimal fail-closed ISO BMFF item inspection for the FFmpeg fallback.
    // Never assume 0:v:0 is the primary image of a grid or multi-item file.
    static boolean singlePrimaryHevc(byte[] bytes) {
        try {
            ByteBuffer b = ByteBuffer.wrap(bytes);
            int meta = -1, metaEnd = -1;
            for (int p=0; p<bytes.length;) {
                int end=boxEnd(b,p,bytes.length);
                if (type(b,p+4,"moov")) return false;
                if (type(b,p+4,"meta")) {
                    if(meta!=-1) return false;
                    meta=p+12; metaEnd=end;
                }
                p=end;
            }
            if(meta<0 || meta>metaEnd) return false;
            int primary=-1, iinf=-1, infoEnd=-1;
            for(int p=meta;p<metaEnd;){
                int end=boxEnd(b,p,metaEnd);
                if(type(b,p+4,"pitm")){
                    if(primary!=-1 || end-p!=14 || b.getInt(p+8)!=0) return false;
                    primary=Short.toUnsignedInt(b.getShort(p+12));
                } else if(type(b,p+4,"iinf")){
                    if(iinf!=-1 || end-p<14 || b.getInt(p+8)!=0 || b.getShort(p+12)!=1) return false;
                    iinf=p+14; infoEnd=end;
                }
                p=end;
            }
            if(primary<1 || iinf<0 || boxEnd(b,iinf,infoEnd)!=infoEnd || infoEnd-iinf<20
                    || !type(b,iinf+4,"infe") || b.getInt(iinf+8)!=0x02000000) return false;
            return Short.toUnsignedInt(b.getShort(iinf+12))==primary && type(b,iinf+16,"hvc1");
        } catch(RuntimeException ex){return false;}
    }
    private static int boxEnd(ByteBuffer b,int offset,int limit) {
        if(offset<0 || offset>limit-8) throw new IllegalArgumentException("Truncated box");
        long size=Integer.toUnsignedLong(b.getInt(offset));
        if(size<8 || size>limit-offset) throw new IllegalArgumentException("Invalid box");
        return offset+(int)size;
    }
    private static boolean type(ByteBuffer b,int offset,String text) {
        for(int i=0;i<4;i++) if(b.get(offset+i)!=(byte)text.charAt(i))return false;
        return true;
    }
}
