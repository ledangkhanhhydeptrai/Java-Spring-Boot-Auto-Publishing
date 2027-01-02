package com.socialhub.media.drive;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import javax.imageio.ImageIO;

public class CompanyThreadsImageRecoverySmoke {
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

    void boundedImageRecovery() throws Exception {
        var image=new BufferedImage(1440,1080,BufferedImage.TYPE_INT_RGB);
        var random=new Random(1818);
        for(int y=0;y<1080;y++)for(int x=0;x<1440;x++)image.setRGB(x,y,random.nextInt());
        var out=new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image,"png",out));
        byte[] original=out.toByteArray(),saved=original.clone();
        byte[] normal=CompanyThreadsImageOptimizer.prepareLarge(original,"image/png",1440,7_500_000);
        var decoded=ImageIO.read(new ByteArrayInputStream(normal));
        assertEquals(1440,decoded.getWidth());
        byte[] bounded=CompanyThreadsImageOptimizer.prepareLarge(original,"image/png",1440,300_000);
        var smaller=ImageIO.read(new ByteArrayInputStream(bounded));
        assertTrue(bounded.length<=300_000);
        assertTrue(smaller.getWidth()>=720 && smaller.getWidth()<1440);
        assertEquals(smaller.getWidth()*3/4,smaller.getHeight());
        assertArrayEquals(saved,original);
        assertEquals(CompanyThreadsImageOptimizer.Rejection.QUALITY_FLOOR,
                assertThrows(CompanyThreadsImageOptimizer.Rejected.class,
                    ()->CompanyThreadsImageOptimizer.prepareLarge(original,"image/png",1440,1)).reason);
        assertEquals(CompanyThreadsImageOptimizer.Rejection.MIME_MISMATCH,
                assertThrows(CompanyThreadsImageOptimizer.Rejected.class,
                    ()->CompanyThreadsImageOptimizer.prepareLarge(original,"image/jpeg",1440,7_500_000)).reason);
        assertEquals(CompanyThreadsImageOptimizer.Rejection.NO_DECODER,
                assertThrows(CompanyThreadsImageOptimizer.Rejected.class,
                    ()->CompanyThreadsImageOptimizer.prepareLarge(new byte[]{1,2,3},"image/jpeg",1440,7_500_000)).reason);
        System.out.println("IMAGE REAL: "+original.length+" -> "+normal.length+" / "+bounded.length+" bytes, "+smaller.getWidth()+"x"+smaller.getHeight());
    }
    void guardedSharedAdmission() {
        var a=new DriveMediaAdmission(3,2);
        UUID w=UUID.randomUUID(),other=UUID.randomUUID();
        try(var video=a.tryEnter(w,true,true)){
            assertNotNull(video);
            assertNull(a.tryEnter(w,false));
            try(var image=a.tryEnter(w,true,true)){
                assertNotNull(image);
                assertNull(a.tryEnter(w,false,true));
                assertNull(a.tryEnter(other,true,true));
                try(var read=a.tryEnter(other,false,true)){
                    assertNotNull(read);
                    assertNull(a.tryEnter(UUID.randomUUID(),false,true));
                }
            }
            try(var read=a.tryEnter(w,false,true)){assertNotNull(read);}
        }
        try(var exclusive=a.tryEnter(w,true)){
            assertNotNull(exclusive);
            assertNull(a.tryEnter(w,true,true));
            exclusive.close();
        }
        try(var recovered=a.tryEnter(w,true,true)){assertNotNull(recovered);}
    }
    public static void main(String[] args)throws Exception{
        var t=new CompanyThreadsImageRecoverySmoke();
        t.boundedImageRecovery();t.guardedSharedAdmission();
        System.out.println("IMAGE AND ADMISSION PASS");
    }
}
