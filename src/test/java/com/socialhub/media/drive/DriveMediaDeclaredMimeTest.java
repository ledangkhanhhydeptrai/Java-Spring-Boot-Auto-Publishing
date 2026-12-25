package com.socialhub.media.drive;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.imageio.ImageIO;
class DriveMediaDeclaredMimeTest {
    private static byte[] image(String format) throws Exception {
        var out=new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(8,8,BufferedImage.TYPE_INT_RGB),format,out));
        return out.toByteArray();
    }
    private static DriveMediaPlan.Asset asset(String mime,byte[] b) throws Exception {
        return new DriveMediaPlan.Asset("source","file",null,"test",mime,b.length,"1",HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(b)),mime.startsWith("video/")?"VIDEO":"IMAGE",null);
    }
    @Test void jpegDeclaredPng() throws Exception { var b=image("jpeg"); DriveMediaPlan.validateBytes(asset("image/png",b),b); }
    @Test void pngDeclaredJpeg() throws Exception { var b=image("png"); DriveMediaPlan.validateBytes(asset("image/jpeg",b),b); }
    @Test void invalidBytesRejected() throws Exception { byte[] b={(byte)255,(byte)216,(byte)255}; var a=asset("image/png",b); assertThrows(DriveMediaPlan.MediaSignatureException.class,()->DriveMediaPlan.validateBytes(a,b)); }
    @Test void checksumStillRequired() throws Exception { var b=image("jpeg"); var a=asset("image/png",b); b[b.length-1]^=1; assertThrows(DriveMediaPlan.AssetRetryException.class,()->DriveMediaPlan.validateBytes(a,b)); }
    @Test void sizeStillRequired() throws Exception { var b=image("jpeg"); var a=asset("image/png",b); assertThrows(DriveMediaPlan.AssetRetryException.class,()->DriveMediaPlan.validateBytes(a,new byte[1])); }
    @Test void videoNotReclassified() throws Exception { var b=image("jpeg"); var a=asset("video/mp4",b); assertThrows(DriveMediaPlan.MediaSignatureException.class,()->DriveMediaPlan.validateBytes(a,b)); }
    @Test void specialFormatNotReclassified() throws Exception { var b=image("jpeg"); var a=asset("image/heic",b); assertThrows(DriveMediaPlan.UnsupportedMimeException.class,()->DriveMediaPlan.validateBytes(a,b)); }
}
