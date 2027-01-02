package com.socialhub.googlesheets.company;
import com.socialhub.media.drive.DriveMediaCenterService.ImagePreparationDeferred;
import java.util.*;

public class CompanySheetImageRecoverySmoke {
    static void assertTrue(boolean b){if(!b)throw new AssertionError("Expected true");}
    static void assertFalse(boolean b){assertTrue(!b);}
    static void assertNull(Object o){assertTrue(o==null);}
    static void assertNotNull(Object o){assertTrue(o!=null);}
    static void assertEquals(Object a,Object b){if(!Objects.equals(a,b))throw new AssertionError("Expected "+a+" got "+b);}
    static void assertArrayEquals(byte[] a,byte[] b){assertTrue(Arrays.equals(a,b));}
    interface Action {void run() throws Exception;}
    static <T extends Throwable>T assertThrows(Class<T> type,Action action){
        try{action.run();}catch(Throwable e){if(type.isInstance(e))return type.cast(e);throw new AssertionError("Wrong failure",e);}
        throw new AssertionError("Expected "+type.getSimpleName());
    }

    void blocksExactRowAndPreservesEarlierReadyRows(){
        for(var reason:ImagePreparationDeferred.Reason.values()){
            var err=new ImagePreparationDeferred(ImagePreparationDeferred.Stage.NORMALIZE,reason);
            var b=new CompanySheetMediaBatch.Builder(List.of(5,6,7));
            b.ready(5);
            var result=b.imageBlocked(6,err.state());
            assertEquals(Set.of(5),result.readyRows());
            assertEquals(6,result.resumeRow());
            assertEquals(err.state(),result.imageWaitState());
            assertFalse(result.uploadRetry());
            assertNull(result.durationBlockedRow());
            assertTrue(CompanySheetDiscoveryRules.orderedHead(err.state()));
            var cursor=CompanySheetDiscoveryRules.imageBlockedCursor(6,err.state());
            assertEquals(6,cursor.nextRow());
            assertFalse(cursor.cycleComplete());
            assertEquals(err.retrySeconds(),cursor.delaySeconds());
            assertEquals(err.state(),CompanySheetDiagnostics.dispatchWait(err.state(),0,false));
        }
        var b=new CompanySheetMediaBatch.Builder(List.of(6));
        b.ready(6);
        assertNull(b.complete().imageWaitState());
        assertThrows(IllegalArgumentException.class,()->CompanySheetDiscoveryRules.imageBlockedCursor(6,"PAUSED"));
    }
    public static void main(String[] args){new CompanySheetImageRecoverySmoke().blocksExactRowAndPreservesEarlierReadyRows();System.out.println("IMAGE ORDERED RECOVERY PASS");}
}
