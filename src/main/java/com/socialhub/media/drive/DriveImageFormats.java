package com.socialhub.media.drive;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Set;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** New still-image inputs; validate signatures before handing bytes to Cloudinary's decoder. */
final class DriveImageFormats {
    private DriveImageFormats() {}
    private static final Set<String> NORMALIZED = Set.of(
            "image/heic", "image/heif", "image/avif", "image/bmp", "image/x-ms-bmp",
            "image/tiff", "image/gif");
    private static final Set<String> HEIF = Set.of("mif1", "heic", "heix", "heim", "heis");
    private static final Set<String> SEQUENCE = Set.of("msf1", "hevc", "hevx", "hevm", "hevs", "avis");

    static boolean normalize(String mime) { return mime != null && NORMALIZED.contains(mime); }

    static boolean valid(String mime, byte[] bytes) {
        if (!normalize(mime)) return false;
        return switch (mime) {
            case "image/heic", "image/heif", "image/avif" -> stillBmff(mime, bytes);
            case "image/bmp", "image/x-ms-bmp" -> bytes.length >= 26 && ascii(bytes, 0, "BM");
            case "image/tiff" -> singlePageTiff(bytes);
            case "image/gif" -> (ascii(bytes, 0, "GIF87a") || ascii(bytes, 0, "GIF89a")) && singleGif(bytes);
            default -> false;
        };
    }

    private static boolean stillBmff(String mime, byte[] bytes) {
        if (bytes.length < 16 || !ascii(bytes, 4, "ftyp")) return false;
        long size = Integer.toUnsignedLong(ByteBuffer.wrap(bytes).getInt());
        if (size < 16 || size > bytes.length || (size - 16) % 4 != 0) return false;
        boolean supported = false;
        for (int i = 8; i < size; i += 4) {
            if (i == 12) continue; // minor version, not a brand
            String brand = new String(bytes, i, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (SEQUENCE.contains(brand)) return false;
            if ("image/avif".equals(mime) ? "avif".equals(brand) : HEIF.contains(brand)) supported = true;
        }
        return supported;
    }

    // Classic TIFF only: require one top-level IFD, not a multipage document.
    private static boolean singlePageTiff(byte[] bytes) {
        if (bytes.length < 14) return false;
        boolean little = ascii(bytes, 0, "II");
        if (!little && !ascii(bytes, 0, "MM")) return false;
        ByteBuffer b = ByteBuffer.wrap(bytes).order(little ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        if (Short.toUnsignedInt(b.getShort(2)) != 42) return false;
        long first = Integer.toUnsignedLong(b.getInt(4));
        if (first < 8 || first > bytes.length - 2L) return false;
        int entries = Short.toUnsignedInt(b.getShort((int) first));
        long next = first + 2L + 12L * entries;
        return entries > 0 && next <= bytes.length - 4L && b.getInt((int) next) == 0;
    }

    // Scan the GIF structure without decoding pixels; never flatten animated GIFs.
    private static boolean singleGif(byte[] bytes) {
        var readers = ImageIO.getImageReadersByFormatName("gif");
        if (!readers.hasNext()) return false;
        var reader = readers.next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, false, true);
            return reader.getNumImages(true) == 1;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            reader.dispose();
        }
    }

    private static boolean ascii(byte[] b, int offset, String value) {
        if (offset < 0 || offset > b.length - value.length()) return false;
        for (int i = 0; i < value.length(); i++) if (b[offset + i] != (byte) value.charAt(i)) return false;
        return true;
    }
}
