package com.socialhub.media.drive;

import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DriveMediaRowRetryTest {
    private static DriveMediaPlan.Asset asset(byte[] bytes) throws Exception {
        return new DriveMediaPlan.Asset("https://drive.google.com/file/d/testFile0001/view","testFile0001",null,
                "test","image/jpeg",bytes.length,"1",HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes)),"IMAGE",null);
    }
    @Test void sameChecksumWrongMediaSignatureIsDefiniteRejection() throws Exception {
        byte[] invalid={1,2,3,4};
        var expected=asset(invalid);
        assertThrows(DriveMediaPlan.MediaSignatureException.class,()->DriveMediaPlan.validateBytes(expected,invalid));
    }
    @Test void changedFileBytesAreNotTreatedAsInvalidMime() throws Exception {
        byte[] original={(byte)255,(byte)216,(byte)255,1};
        var expected=asset(original);
        assertDoesNotThrow(()->DriveMediaPlan.validateBytes(expected,original));
        var shortFile=assertThrows(DriveMediaPlan.AssetRetryException.class,
                ()->DriveMediaPlan.validateBytes(expected,new byte[]{1,2,3}));
        assertEquals(DriveMediaRetryReason.SIZE_CHANGED,shortFile.reason);
        var changed=assertThrows(DriveMediaPlan.AssetRetryException.class,
                ()->DriveMediaPlan.validateBytes(expected,new byte[]{1,2,3,4}));
        assertEquals(DriveMediaRetryReason.CHECKSUM_CHANGED,changed.reason);
    }
    @Test void onlyRateLimitedAndServerFailureAreTemporaryHttpStatus() {
        for(int status:new int[]{429,500,502,503,504,599}) assertTrue(GoogleDriveMediaClient.temporaryHttpStatus(status));
        for(int status:new int[]{200,400,401,403,404,409,416,499}) assertFalse(GoogleDriveMediaClient.temporaryHttpStatus(status));
    }
}
