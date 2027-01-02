package com.socialhub.media.drive;

import java.awt.image.BufferedImage;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import javax.imageio.ImageIO;

public final class CompanyThreadsImageMimeRecoverySmoke {
    private static int checks;
    private static void check(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
        checks++;
    }
    private interface Action{void run()throws Exception;}
    private static <T extends Throwable> T expect(Class<T> kind,Action f) throws Exception {
        try{f.run();}catch(Throwable e){if(kind.isInstance(e)){checks++;return kind.cast(e);}throw new AssertionError("Unexpected error",e);}
        throw new AssertionError("Expected "+kind.getSimpleName());
    }
    private static DriveMediaPlan.Asset asset(byte[] b,String mime)throws Exception{
        return new DriveMediaPlan.Asset("source","fixture",null,"fixture",mime,b.length,
                "1",HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(b)),
                mime.startsWith("video/")?"VIDEO":"IMAGE",null);
    }
    private static byte[] image(String fmt,int w,int h)throws IOException{
        var image=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)image.setRGB(x,y,(x*73+y*17)^((x*y)<<8));
        var out=new ByteArrayOutputStream();
        check(ImageIO.write(image,fmt,out),"image fixture writer");
        return out.toByteArray();
    }
    private static byte[] prepare(DriveMediaPlan.Asset a,byte[] b)throws Exception{
        DriveMediaPlan.validateBytes(a,b);
        String actual=CompanyThreadsImageOptimizer.verifiedStillMime(b,a.mime());
        return CompanyThreadsImageOptimizer.prepareLarge(b,actual,1440,7_500_000);
    }
    private static byte[] withOrientation6(byte[] jpeg)throws IOException {
        // APP1 EXIF, little endian TIFF, one orientation SHORT field with value six.
        byte[] exif={ (byte)0xff,(byte)0xe1,0,34,'E','x','i','f',0,0,
                'I','I',42,0,8,0,0,0,1,0,0x12,1,3,0,1,0,0,0,6,0,0,0,0,0,0,0};
        var out=new ByteArrayOutputStream();
        out.write(jpeg,0,2);out.write(exif);out.write(jpeg,2,jpeg.length-2);
        return out.toByteArray();
    }
    private static byte[] withAnimationChunk(byte[] png)throws IOException{
        // Insert an acTL chunk immediately after IHDR. Valid CRC; no video or client data.
        byte[] chunk={'a','c','T','L',0,0,0,2,0,0,0,0};
        var crc=new java.util.zip.CRC32();crc.update(chunk);
        var out=new ByteArrayOutputStream();
        out.write(png,0,33);
        var d=new DataOutputStream(out);d.writeInt(8);d.write(chunk);d.writeInt((int)crc.getValue());
        out.write(png,33,png.length-33);
        return out.toByteArray();
    }
    public static void main(String[] args)throws Exception{
        UUID workspace=UUID.randomUUID();
        byte[] jpeg=image("jpeg",1206,2148),before=jpeg.clone();
        var a=asset(jpeg,"image/png");
        DriveMediaPlan.validateBytes(a,jpeg);
        // Old V114.18 route: strict declared MIME still rejects after verified signature/decode.
        check(expect(CompanyThreadsImageOptimizer.Rejected.class,()->CompanyThreadsImageOptimizer
                .prepareLarge(jpeg,a.mime(),1440,7_500_000)).reason==
                CompanyThreadsImageOptimizer.Rejection.MIME_MISMATCH,"old failure reproduced");
        String key=DriveMediaPlan.assetKey(workspace,a);
        byte[] output=prepare(a,jpeg);
        var decoded=ImageIO.read(new ByteArrayInputStream(output));
        check(decoded.getHeight()==1440 && decoded.getWidth()==808,"portrait resize");
        check("image/jpeg".equals(DriveMediaPlan.jpegOrPngSignature(output)),"jpeg delivery");
        check(output.length<=7_500_000,"output cap");
        check(Arrays.equals(jpeg,before),"original unchanged");
        check(key.equals(DriveMediaPlan.assetKey(workspace,a))&&"image/png".equals(a.mime()),"mapping and metadata unchanged");
        byte[] rotated=withOrientation6(jpeg);
        decoded=ImageIO.read(new ByteArrayInputStream(prepare(asset(rotated,"image/png"),rotated)));
        check(decoded.getWidth()==1440 && decoded.getHeight()==808,"actual JPEG EXIF applied");
        byte[] png=image("png",32,48);
        decoded=ImageIO.read(new ByteArrayInputStream(prepare(asset(png,"image/jpeg"),png)));
        check(decoded.getWidth()==32 && decoded.getHeight()==48,"reverse mismatch");
        byte[] apng=withAnimationChunk(png);
        check(expect(CompanyThreadsImageOptimizer.Rejected.class,()->prepare(asset(apng,"image/jpeg"),apng))
                .reason==CompanyThreadsImageOptimizer.Rejection.ANIMATED_PNG,"actual PNG animated rejected");
        byte[] corrupt=jpeg.clone();corrupt[corrupt.length-1]^=1;
        expect(DriveMediaPlan.AssetRetryException.class,()->prepare(a,corrupt));
        expect(DriveMediaPlan.AssetRetryException.class,()->prepare(a,new byte[1]));
        byte[] truncated={(byte)0xff,(byte)0xd8,(byte)0xff};
        expect(DriveMediaPlan.MediaSignatureException.class,()->prepare(asset(truncated,"image/png"),truncated));
        expect(DriveMediaPlan.MediaSignatureException.class,()->prepare(asset(jpeg,"video/mp4"),jpeg));
        expect(DriveMediaPlan.UnsupportedMimeException.class,()->prepare(asset(jpeg,"image/heic"),jpeg));
        System.out.println("MIME RECOVERY "+checks+" CHECKS PASS: simulated "+jpeg.length+" bytes JPEG declared PNG -> "+output.length+" bytes JPEG 808x1440");
    }
}
