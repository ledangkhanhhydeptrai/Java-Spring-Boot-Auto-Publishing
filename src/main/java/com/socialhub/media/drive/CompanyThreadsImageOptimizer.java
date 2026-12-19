package com.socialhub.media.drive;

import java.awt.image.BufferedImage;
import java.io.*;
import javax.imageio.*;
import javax.imageio.stream.*;

/** Bounded still-image conversion. Never changes the source Drive file. */
final class CompanyThreadsImageOptimizer {
    private static final int TARGET = 7_500_000;
    private static final long MAX_PIXELS = 24_000_000L;
    private CompanyThreadsImageOptimizer() {}
    static boolean supports(String mime) { return "image/jpeg".equals(mime) || "image/png".equals(mime); }
    static byte[] optimize(byte[] bytes,String mime) throws IOException {
        if (!supports(mime) || bytes.length > CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX) throw new IOException("Unsupported optimization input");
        if (bytes.length <= CompanyMediaSizePolicy.THREADS_IMAGE_MAX) return bytes;
        try (var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers=ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new IOException("No image decoder");
            var reader=readers.next();
            try {
                reader.setInput(in,true,true);
                int w=reader.getWidth(0), h=reader.getHeight(0);
                if(w<1 || h<1 || (long)w*h>MAX_PIXELS) throw new IOException("Image pixel budget exceeded");
                // Preserve PNG transparency and JPEG EXIF orientation by refusing inputs
                // that would need metadata/alpha conversion rather than silently changing them.
                if ("image/jpeg".equals(mime) && hasExif(bytes)) throw new IOException("EXIF image requires orientation-aware conversion");
                BufferedImage source=reader.read(0);
                try {
                    if(source.getColorModel().hasAlpha()) throw new IOException("Transparent image requires alpha-preserving conversion");
                    BufferedImage rgb=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
                    try {
                        int[] row=new int[w];
                        for(int y=0;y<h;y++) {
                            source.getRGB(0,y,w,1,row,0,w);
                            rgb.setRGB(0,y,w,1,row,0,w);
                        }
                        for(float q:new float[]{.90f,.80f,.70f,.60f,.50f,.40f,.30f}) {
                            byte[] encoded=jpeg(rgb,q);
                            if(encoded.length<=TARGET) return encoded;
                        }
                    } finally {rgb.flush();}
                } finally {source.flush();}
                throw new IOException("Cannot optimize within output limit");
            } finally {reader.dispose();}
        }
    }
    private static boolean hasExif(byte[] b) {
        int p=2;
        while(p+4<=b.length && (b[p]&255)==255) {
            int marker=b[p+1]&255;
            if(marker==0xda || marker==0xd9) break;
            int n=((b[p+2]&255)<<8)|(b[p+3]&255);
            if(n<2 || p+2L+n>b.length) return true;
            if(marker==0xe1) return true;
            p+=2+n;
        }
        return false;
    }
    private static byte[] jpeg(BufferedImage image,float quality) throws IOException {
        var writers=ImageIO.getImageWritersByFormatName("jpeg");
        if(!writers.hasNext()) throw new IOException("No JPEG encoder");
        var writer=writers.next();
        var buffer=new ByteArrayOutputStream();
        try(var out=new MemoryCacheImageOutputStream(buffer)) {
            writer.setOutput(out);
            var param=writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null,new IIOImage(image,null,null),param);
            out.flush();
        } finally {writer.dispose();}
        return buffer.toByteArray();
    }
}
