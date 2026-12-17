package com.socialhub.media.drive;

import java.util.List;
import java.util.UUID;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import com.socialhub.media.service.implement.CloudinaryImageUrl;
import java.util.Set;

public final class DriveMediaMimeSmoke {
    private static final String ID="mediaId12345";
    private static final String URL="https://drive.google.com/file/d/"+ID+"/view";
    private static int checks;
    private static void check(boolean pass) {
        if (!pass) throw new AssertionError("Check "+(checks+1));
        checks++;
    }
    private static DriveMediaPlan.Plan plan(String mime, boolean downloadable, boolean authorized) {
        var drive=new DriveMediaPlan.Drive() {
            public DriveMediaPlan.FileInfo get(String id,String key) {
                return new DriveMediaPlan.FileInfo(id,key,"test",mime,100,"1",
                        "0".repeat(32),downloadable,false,null);
            }
            public List<DriveMediaPlan.FileInfo> children(DriveMediaPlan.FileInfo folder) {
                return List.of();
            }
        };
        return DriveMediaPlan.plan(URL,"",authorized?Set.of(ID):Set.of(),drive,
                new DriveMediaPlan.Limits(10,20,2,10000,10000,20000));
    }
    private static byte[] bmff(String... brands) {
        ByteBuffer b=ByteBuffer.allocate(12+4*brands.length);
        b.putInt(b.capacity()).put("ftyp".getBytes(StandardCharsets.US_ASCII));
        b.put(brands[0].getBytes(StandardCharsets.US_ASCII)).putInt(0);
        for(int i=1;i<brands.length;i++) b.put(brands[i].getBytes(StandardCharsets.US_ASCII));
        return b.array();
    }
    private static DriveMediaPlan.Asset asset(String mime,byte[] bytes) throws Exception {
        return new DriveMediaPlan.Asset(URL,ID,null,"test",mime,bytes.length,"1",
                HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes)),"IMAGE",null);
    }
    private static void accepted(String mime,byte[] bytes) throws Exception {
        DriveMediaPlan.validateBytes(asset(mime,bytes),bytes);
        check(true);
    }
    private static void rejected(String mime,byte[] bytes) throws Exception {
        try { DriveMediaPlan.validateBytes(asset(mime,bytes),bytes); throw new AssertionError("Expected invalid format"); }
        catch(DriveMediaPlan.UnsupportedMimeException expected) { check(true); }
    }
    private static byte[] image(String format) throws Exception {
        var bytes=new ByteArrayOutputStream();
        if(!ImageIO.write(new BufferedImage(8,8,BufferedImage.TYPE_INT_RGB),format,bytes))
            throw new AssertionError("No ImageIO writer: "+format);
        return bytes.toByteArray();
    }
    private static byte[] animatedGif() throws Exception {
        var bytes=new ByteArrayOutputStream();
        var writer=ImageIO.getImageWritersByFormatName("gif").next();
        try(var output=new javax.imageio.stream.MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(null);
            for(int i=0;i<2;i++) writer.writeToSequence(new javax.imageio.IIOImage(
                    new BufferedImage(8,8,BufferedImage.TYPE_INT_RGB),null,null),null);
            writer.endWriteSequence();
        } finally { writer.dispose(); }
        return bytes.toByteArray();
    }
    public static void main(String[] args) {
        try { run(); } catch(Exception ex) { throw new AssertionError(ex); }
    }
    private static void run() throws Exception {
        for(String mime: new String[]{"image/heic-sequence","image/heif-sequence","image/svg+xml","application/octet-stream","application/pdf","",null}) {
            try { plan(mime,true,true); throw new AssertionError("Expected unsupported MIME"); }
            catch(DriveMediaPlan.UnsupportedMimeException e) {
                check("Unsupported or unknown Drive media MIME".equals(e.getMessage()));
            }
        }
        check("IMAGE".equals(plan("image/png",true,true).assets().getFirst().type()));
        check("VIDEO".equals(plan("video/mp4",true,true).assets().getFirst().type()));
        try { plan("image/png",false,true); throw new AssertionError("Expected permission rejection"); }
        catch(IllegalArgumentException e) { check(!(e instanceof DriveMediaPlan.UnsupportedMimeException)); }
        try { plan("image/png",true,false); throw new AssertionError("Expected unauthorized root rejection"); }
        catch(IllegalArgumentException e) { check(!(e instanceof DriveMediaPlan.UnsupportedMimeException)); }
        for(String mime: new String[]{"image/jpeg","image/png","image/webp","image/heic","image/heif",
                "image/avif","image/bmp","image/x-ms-bmp","image/tiff","image/gif"}) {
            check("IMAGE".equals(plan(mime,true,true).assets().getFirst().type()));
        }
        accepted("image/heic",bmff("heic","mif1"));
        accepted("image/heif",bmff("mif1","heix"));
        accepted("image/avif",bmff("avif","mif1"));
        rejected("image/heic",bmff("mp42","isom"));
        rejected("image/heic",bmff("heic","msf1"));
        rejected("image/avif",bmff("avif","avis"));
        rejected("image/heic",new byte[]{1,2,3});
        rejected("image/heic",image("png"));
        accepted("image/bmp",image("bmp"));
        accepted("image/x-ms-bmp",image("bmp"));
        accepted("image/tiff",image("tiff"));
        accepted("image/gif",image("gif"));
        rejected("image/gif",animatedGif());
        rejected("image/tiff",image("png"));
        UUID workspace=UUID.fromString("00000000-0000-0000-0000-000000000001");
        byte[] old=image("jpeg");
        var original=asset("image/jpeg",old);
        check(DriveMediaPlan.assetKey(workspace,original).equals("drive_v2_"+DriveMediaPlan.sha256(
                workspace+"|"+ID+"|1|"+original.md5()+"|IMAGE")));
        var newAsset=asset("image/heic",bmff("heic","mif1"));
        check(DriveMediaPlan.assetKey(workspace,newAsset).equals("drive_v2_"+DriveMediaPlan.sha256(
                workspace+"|"+ID+"|1|"+newAsset.md5()+"|IMAGE|jpg-v1")));
        try { DriveMediaPlan.validateBytes(newAsset,bmff("heix","mif1")); throw new AssertionError("Expected MD5 rejection"); }
        catch(IllegalStateException expected) { check(true); }
        check(CloudinaryImageUrl.isJpegDeliveryUrl("https://res.cloudinary.com/test/image/upload/v1/file.jpg"));
        check(!CloudinaryImageUrl.isJpegDeliveryUrl("https://res.cloudinary.com/test/image/upload/v1/file.heic"));
        check(!CloudinaryImageUrl.isJpegDeliveryUrl("https://example.com/test/image/upload/file.jpg"));
        System.out.println("DRIVE MIME SMOKE PASS: "+checks);
    }
}
