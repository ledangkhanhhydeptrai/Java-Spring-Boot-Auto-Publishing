package com.socialhub.media.drive;

import java.awt.image.BufferedImage;
import java.io.*;
import javax.imageio.*;
import javax.imageio.stream.*;

/** Bounded still-image conversion. Never changes the source Drive file. */
final class CompanyThreadsImageOptimizer {
    private static final int TARGET = 7_500_000;
    private static final long MAX_PIXELS = 24_000_000L;
    enum Rejection {
        UNSUPPORTED_INPUT, NO_DECODER, MIME_MISMATCH, PIXEL_LIMIT, QUALITY_FLOOR,
        INVALID_PNG, ANIMATED_PNG, INVALID_JPEG_METADATA, INVALID_EXIF
    }
    static final class Rejected extends IOException {
        final Rejection reason;
        Rejected(Rejection reason){super(reason.name());this.reason=reason;}
        Rejected(Rejection reason,Throwable cause){super(reason.name(),cause);this.reason=reason;}
    }
    private CompanyThreadsImageOptimizer() {}
    static boolean supports(String mime) { return "image/jpeg".equals(mime) || "image/png".equals(mime); }
    /** Called only after DriveMediaPlan.validateBytes (including MD5, size and
     * bounded decode for mismatch). This changes decoder input, NOT asset metadata. */
    static String verifiedStillMime(byte[] bytes,String declared) throws IOException {
        if(!supports(declared) || bytes.length>CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX)
            throw new Rejected(Rejection.UNSUPPORTED_INPUT);
        String actual=DriveMediaPlan.jpegOrPngSignature(bytes);
        if(actual==null)throw new Rejected(Rejection.MIME_MISMATCH);
        return actual;
    }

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

    /** Prepares a bounded, orientation-correct JPEG without a second lossy upload transform. */
    static byte[] prepareLarge(byte[] bytes, String mime) throws IOException {
        return prepareLarge(bytes,mime,2048,TARGET,false);
    }
    static byte[] prepareLarge(byte[] bytes, String mime,int dimension,long target) throws IOException {
        return prepareLarge(bytes,mime,dimension,target,true);
    }
    private static byte[] prepareLarge(byte[] bytes,String mime,int dimension,long target,boolean strict) throws IOException {
        if(dimension<1||dimension>2048||target<1||target>TARGET)throw new IOException("Invalid image policy");
        if (!supports(mime) || bytes.length > CompanyMediaSizePolicy.THREADS_IMAGE_INPUT_MAX)
            throw new Rejected(Rejection.UNSUPPORTED_INPUT);
        int orientation = "image/jpeg".equals(mime) ? orientation(bytes) : 1;
        try (var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new Rejected(Rejection.NO_DECODER);
            var reader = readers.next();
            try {
                if(strict) {
                    String format=reader.getFormatName();
                    if(("image/jpeg".equals(mime) && !"JPEG".equalsIgnoreCase(format))
                            || ("image/png".equals(mime) && !"PNG".equalsIgnoreCase(format)))
                        throw new Rejected(Rejection.MIME_MISMATCH);
                    if("image/png".equals(mime)) rejectAnimatedPng(bytes);
                }
                reader.setInput(in, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || (long) w * h > 120_000_000L)
                    throw new Rejected(Rejection.PIXEL_LIMIT);
                int sample = Math.max(1, (Math.max(w,h) + 4095) / 4096);
                var param = reader.getDefaultReadParam();
                param.setSourceSubsampling(sample,sample,0,0);
                BufferedImage source = reader.read(0,param);
                try {
                    boolean swap = orientation >= 5;
                    int sw = source.getWidth(), sh = source.getHeight();
                    double scale = Math.min(1.0, (double)dimension / Math.max(sw,sh));
                    int dw = Math.max(1,(int)Math.round(sw*scale));
                    int dh = Math.max(1,(int)Math.round(sh*scale));
                    BufferedImage rgb = new BufferedImage(swap?dh:dw,swap?dw:dh,BufferedImage.TYPE_INT_RGB);
                    try {
                        var g = rgb.createGraphics();
                        try {
                            g.setColor(java.awt.Color.WHITE);
                            g.fillRect(0,0,rgb.getWidth(),rgb.getHeight());
                            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                                    java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                            switch (orientation) {
                                case 2 -> { g.translate(dw,0); g.scale(-1,1); }
                                case 3 -> { g.translate(dw,dh); g.rotate(Math.PI); }
                                case 4 -> { g.translate(0,dh); g.scale(1,-1); }
                                case 5 -> g.transform(new java.awt.geom.AffineTransform(0,1,1,0,0,0));
                                case 6 -> { g.translate(dh,0); g.rotate(Math.PI/2); }
                                case 7 -> g.transform(new java.awt.geom.AffineTransform(0,-1,-1,0,dh,dw));
                                case 8 -> { g.translate(0,dw); g.rotate(-Math.PI/2); }
                                default -> {}
                            }
                            g.drawImage(source,0,0,dw,dh,null);
                        } finally { g.dispose(); }
                        for (float q : new float[]{.96f,.94f,.92f,.90f,.88f}) {
                            byte[] encoded = jpeg(rgb,q);
                            if (encoded.length <= target) return encoded;
                        }
                        // Only self-hosted strict mode: preserve the quality floor and aspect ratio,
                        // use a bounded smaller derivative if the configured cap is unusually low.
                        // Original bytes remain archived; never upscale or shrink below a 720px long edge.
                        if(strict) {
                            int max=Math.max(rgb.getWidth(),rgb.getHeight());
                            for(int bound:new int[]{1080,900,720}) {
                                if(bound>=max)continue;
                                double factor=(double)bound/max;
                                var smaller=new BufferedImage(Math.max(1,(int)Math.round(rgb.getWidth()*factor)),
                                        Math.max(1,(int)Math.round(rgb.getHeight()*factor)),BufferedImage.TYPE_INT_RGB);
                                try {
                                    var scaled=smaller.createGraphics();
                                    try{
                                        scaled.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                                                java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                                        scaled.drawImage(rgb,0,0,smaller.getWidth(),smaller.getHeight(),null);
                                    }finally{scaled.dispose();}
                                    for(float q:new float[]{.96f,.94f,.92f,.90f,.88f}){
                                        byte[] encoded=jpeg(smaller,q);
                                        if(encoded.length<=target)return encoded;
                                    }
                                }finally{smaller.flush();}
                            }
                        }
                        throw new Rejected(Rejection.QUALITY_FLOOR);
                    } finally { rgb.flush(); }
                } finally { source.flush(); }
            } finally { reader.dispose(); }
        }
    }

    private static void rejectAnimatedPng(byte[] b) throws IOException {
        // PNG chunk lengths are unsigned; do not scan compressed pixels for a marker.
        for(int p=8;p+12<=b.length;) {
            long n=((b[p]&255L)<<24)|((b[p+1]&255L)<<16)|((b[p+2]&255L)<<8)|(b[p+3]&255L);
            if(n>b.length-p-12L)throw new Rejected(Rejection.INVALID_PNG);
            if(b[p+4]=='a' && b[p+5]=='c' && b[p+6]=='T' && b[p+7]=='L')
                throw new Rejected(Rejection.ANIMATED_PNG);
            p+=(int)n+12;
        }
    }

    private static int orientation(byte[] b) throws IOException {
        int p = 2;
        while (p+4 <= b.length && (b[p]&255)==255) {
            int marker=b[p+1]&255;
            if (marker==0xda || marker==0xd9) break;
            if (marker==0xff) { p++; continue; }
            int n=((b[p+2]&255)<<8)|(b[p+3]&255);
            if (n<2 || p+2L+n>b.length) throw new Rejected(Rejection.INVALID_JPEG_METADATA);
            if (marker==0xe1 && n>=8 && b[p+4]=='E' && b[p+5]=='x' &&
                    b[p+6]=='i' && b[p+7]=='f' && b[p+8]==0 && b[p+9]==0) {
                try {
                    var t=java.nio.ByteBuffer.wrap(b,p+10,n-8).slice();
                    short order=t.getShort(0);
                    if(order==0x4949) t.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    else if(order!=0x4d4d) throw new Rejected(Rejection.INVALID_EXIF);
                    if(t.getShort(2)!=42) throw new Rejected(Rejection.INVALID_EXIF);
                    int offset=t.getInt(4);
                    int count=Short.toUnsignedInt(t.getShort(offset));
                    for(int i=0;i<count;i++) {
                        int e=Math.addExact(offset,2+12*i);
                        if(Short.toUnsignedInt(t.getShort(e))==0x112) {
                            if(t.getShort(e+2)!=3 || t.getInt(e+4)!=1)
                                throw new Rejected(Rejection.INVALID_EXIF);
                            int value=Short.toUnsignedInt(t.getShort(e+8));
                            if(value<1 || value>8) throw new Rejected(Rejection.INVALID_EXIF);
                            return value;
                        }
                    }
                    return 1;
                } catch (IndexOutOfBoundsException | ArithmeticException ex) {
                    throw new Rejected(Rejection.INVALID_EXIF,ex);
                }
            }
            p+=2+n;
        }
        return 1;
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
