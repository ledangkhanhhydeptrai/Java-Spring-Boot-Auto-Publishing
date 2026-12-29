package com.socialhub.tiktok;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Bounded MP4 metadata preflight for the Direct Post pilot.
 * Reads sample descriptions and timing tables, not encoded frames.
 * Non-fragmented MP4 with one video track only; no external process or network.
 */
public final class TikTokMediaValidator {
    private static final int MIN_DIMENSION = 360;
    private static final int MAX_DIMENSION = 4096;
    private static final int MAX_TIMING_ENTRIES = 100_000;
    private static final int MAX_BOXES = 100_000;
    private static final Set<String> VIDEO_CODECS = Set.of("avc1", "avc3", "hvc1", "hev1", "vp08", "vp09");

    private TikTokMediaValidator() {}

    public record Metadata(String codec, int width, int height, double frameRate,
                           double durationSeconds, boolean variableTiming) {}
    private record Box(int payload, int end, String type) {}

    public static Metadata inspect(byte[] bytes) {
        if (bytes == null || bytes.length < 12 || bytes.length > TikTokSettings.MAX_BYTES)
            throw invalid("Chọn video MP4 tối đa 20 MiB.");
        return new Parser(bytes).inspect();
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    private static IllegalArgumentException malformed() {
        return invalid("Không đọc được cấu trúc video MP4. Xuất lại MP4 H.264, 30 FPS (không fragmented).");
    }

    private static final class Parser {
        private final ByteBuffer data;
        private int boxes;

        Parser(byte[] bytes) {
            data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        }

        Metadata inspect() {
            Box root = new Box(0, data.capacity(), "root");
            Box ftyp = required(root, "ftyp");
            if (ftyp.payload() != 8 || ftyp.end() - ftyp.payload() < 8) throw malformed();
            Box moov = required(root, "moov");
            Box mdat = required(root, "mdat");
            Box mvhd = required(moov, "mvhd");
            double movieDuration = movieDuration(mvhd);
            if (mdat.end() == mdat.payload() || optional(root, "moof") != null ||
                    optional(moov, "mvex") != null)
                throw invalid("Direct Post cần MP4 thông thường, không hỗ trợ MP4 fragmented. Xuất lại MP4 H.264, 30 FPS.");

            Box video = null;
            for (int p = moov.payload(); p < moov.end();) {
                Box child = box(p, moov.end());
                if ("trak".equals(child.type())) {
                    Box mdia = required(child, "mdia");
                    Box hdlr = required(mdia, "hdlr");
                    need(hdlr, 12);
                    if ("vide".equals(fourcc(hdlr.payload() + 8))) {
                        if (video != null) throw invalid("Video có nhiều track hình; xuất lại MP4 chỉ có một track video.");
                        video = mdia;
                    }
                }
                p = child.end();
            }
            if (video == null) throw invalid("MP4 không có track video.");
            Box mdhd = required(video, "mdhd");
            need(mdhd, 20);
            int version = Byte.toUnsignedInt(data.get(mdhd.payload()));
            if (version != 0 && version != 1) throw malformed();
            int timescaleOffset = version == 1 ? 20 : 12;
            need(mdhd, version == 1 ? 32 : 20);
            long timescale = u32(mdhd.payload() + timescaleOffset);
            if (timescale == 0) throw malformed();

            Box stbl = required(required(video, "minf"), "stbl");
            Box stsd = required(stbl, "stsd");
            need(stsd, 8);
            if (u32(stsd.payload() + 4) != 1) throw invalid("MP4 có nhiều mô tả codec; xuất lại video H.264.");
            Box entry = box(stsd.payload() + 8, stsd.end());
            if (entry.end() != stsd.end()) throw malformed();
            if (!VIDEO_CODECS.contains(entry.type()))
                throw invalid("Codec video không hỗ trợ. Xuất lại MP4 H.264 (khuyến nghị).");
            need(entry, 78);
            int width = Short.toUnsignedInt(data.getShort(entry.payload() + 24));
            int height = Short.toUnsignedInt(data.getShort(entry.payload() + 26));
            if (width < MIN_DIMENSION || width > MAX_DIMENSION || height < MIN_DIMENSION || height > MAX_DIMENSION)
                throw invalid("Độ phân giải " + width + " × " + height + " không hợp lệ; mỗi chiều phải từ 360 đến 4096 px.");

            Box stts = required(stbl, "stts");
            need(stts, 8);
            long entries = u32(stts.payload() + 4);
            if (entries == 0 || entries > MAX_TIMING_ENTRIES ||
                    8L + entries * 8 != stts.end() - stts.payload()) throw malformed();
            long frames = 0;
            double ticks = 0;
            long minDelta = Long.MAX_VALUE;
            long maxDelta = 0;
            for (int p = stts.payload() + 8; p < stts.end(); p += 8) {
                long count = u32(p);
                long delta = u32(p + 4);
                if (count == 0 || delta == 0) throw malformed();
                frames += count;
                ticks += (double) count * delta;
                minDelta = Math.min(minDelta, delta);
                maxDelta = Math.max(maxDelta, delta);
            }
            Box stsz = optional(stbl, "stsz");
            Box stz2 = optional(stbl, "stz2");
            if ((stsz == null) == (stz2 == null)) throw malformed();
            Box sizes = stsz == null ? stz2 : stsz;
            need(sizes, 12);
            if (u32(sizes.payload() + 8) != frames) throw malformed();
            if (stsz != null) {
                long fixedSize = u32(stsz.payload() + 4);
                if (stsz.end() - stsz.payload() != 12L + (fixedSize == 0 ? 4L * frames : 0L))
                    throw malformed();
            } else {
                int bits = Byte.toUnsignedInt(data.get(sizes.payload() + 7));
                if (!(bits == 4 || bits == 8 || bits == 16) ||
                        sizes.end() - sizes.payload() != 12L + (frames * bits + 7L) / 8L)
                    throw malformed();
            }
            double duration = ticks / timescale;
            double fps = frames / duration;
            if (!Double.isFinite(fps) || !Double.isFinite(duration) || duration <= 0) throw malformed();
            if (fps < 23.0 - 1e-9 || fps > 60.0 + 1e-9)
                throw invalid(String.format(java.util.Locale.ROOT,
                        "FPS trung bình %.2f nằm ngoài giới hạn 23–60 FPS. Xuất lại MP4 30 FPS.", fps));
            // Allow rounding by one media timescale tick. Reject clear out-of-range
            // sample timing, rather than treating a valid average as proof for VFR.
            if (minDelta + 1.0 < timescale / 60.0 || maxDelta - 1.0 > timescale / 23.0)
                throw invalid("Tốc độ khung hình không ổn định hoặc ngoài 23–60 FPS. Xuất lại video 30 FPS cố định.");
            duration = Math.max(duration, movieDuration);
            if (duration > 600.0)
                throw invalid("Video vượt quá thời lượng tối đa 10 phút.");
            return new Metadata(codecLabel(entry.type()), width, height, fps, duration, maxDelta - minDelta > 1);
        }

        private double movieDuration(Box mvhd) {
            need(mvhd, 20);
            int version = Byte.toUnsignedInt(data.get(mvhd.payload()));
            if (version != 0 && version != 1) throw malformed();
            need(mvhd, version == 1 ? 32 : 20);
            long scale = u32(mvhd.payload() + (version == 1 ? 20 : 12));
            long duration = version == 1 ? data.getLong(mvhd.payload() + 24) : u32(mvhd.payload() + 16);
            if (scale == 0 || duration <= 0 || (version == 0 && duration == 0xffffffffL)) throw malformed();
            return (double) duration / scale;
        }

        private Box required(Box parent, String type) {
            Box found = optional(parent, type);
            if (found == null) throw malformed();
            return found;
        }

        private Box optional(Box parent, String type) {
            Box result = null;
            for (int p = parent.payload(); p < parent.end();) {
                Box b = box(p, parent.end());
                if (type.equals(b.type())) {
                    if (result != null) throw malformed();
                    result = b;
                }
                p = b.end();
            }
            return result;
        }

        private Box box(int pos, int end) {
            if (++boxes > MAX_BOXES || end - pos < 8) throw malformed();
            long size = u32(pos);
            String type = fourcc(pos + 4);
            int header = 8;
            if (size == 1) {
                if (end - pos < 16) throw malformed();
                size = data.getLong(pos + 8);
                header = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < header || size > end - pos) throw malformed();
            return new Box(pos + header, pos + (int) size, type);
        }

        private long u32(int p) {
            return Integer.toUnsignedLong(data.getInt(p));
        }

        private String fourcc(int p) {
            return new String(data.array(), p, 4, StandardCharsets.ISO_8859_1);
        }

        private void need(Box b, int count) {
            if (b.end() - b.payload() < count) throw malformed();
        }
    }

    private static String codecLabel(String type) {
        return switch (type) {
            case "avc1", "avc3" -> "H.264";
            case "hvc1", "hev1" -> "H.265";
            case "vp08" -> "VP8";
            case "vp09" -> "VP9";
            default -> throw malformed();
        };
    }
}
