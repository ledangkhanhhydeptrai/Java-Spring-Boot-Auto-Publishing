package com.socialhub.media.drive;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DriveThreadsRevisionLimitTest {
    @Test void optimizedImageUsesScopedLimitWithoutSkippingRevision() {
        var client=spy(new GoogleDriveMediaClient());
        String id="validDriveId12345", md5="0123456789abcdef0123456789abcdef";
        long size=20L*1024*1024;
        var asset=new DriveMediaPlan.Asset("https://drive.google.com/file/d/"+id+"/view",id,null,"image.jpg","image/jpeg",size,"1",md5,"IMAGE",null);
        doReturn(new DriveMediaPlan.FileInfo(id,null,"image.jpg","image/jpeg",size,"1",md5,true,false,null)).when(client).get(id,null);
        assertThrows(IllegalArgumentException.class,()->client.verifyRevision(asset));
        verify(client,never()).get(id,null);
        assertDoesNotThrow(()->client.verifyRevision(asset,true));
        verify(client).get(id,null);
        doReturn(new DriveMediaPlan.FileInfo(id,null,"image.jpg","image/jpeg",size,"2",md5,true,false,null)).when(client).get(id,null);
        assertThrows(DriveMediaPlan.AssetRetryException.class,()->client.verifyRevision(asset,true));
        var oversized=new DriveMediaPlan.Asset(asset.sourceUrl(),id,null,"image.jpg","image/jpeg",31L*1024*1024,"1",md5,"IMAGE",null);
        assertThrows(IllegalArgumentException.class,()->client.verifyRevision(oversized,true));
    }
}
