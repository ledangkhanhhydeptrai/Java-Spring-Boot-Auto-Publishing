package com.socialhub.media.selfhost;

import java.io.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

public class MediaWriterContentionSmoke {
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

    void classifyActualWriterContentionAndRecover() throws Exception {
        Path root=Files.createTempDirectory("sh-image-contention").toRealPath();
        var executor=Executors.newFixedThreadPool(2);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var storage=new LocalMediaStore(root,"https://media.example.test",new byte[32],
                2L*1024*1024*1024,7_500_000,250_000_000,7200,Clock.systemUTC())){
            var w=UUID.randomUUID();
            String key="drive_v2_"+"a".repeat(64),other="drive_v2_"+"b".repeat(64);
            var task=executor.submit(()->storage.put(w,key,"jpg",new InputStream(){
                boolean sent;
                @Override public int read() throws IOException {
                    if(sent)return -1;
                    entered.countDown();
                    try{if(!release.await(10,TimeUnit.SECONDS))throw new IOException("Test latch timeout");}
                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
                    sent=true;return 42;
                }
                @Override public int read(byte[] b,int off,int len)throws IOException {
                    int n=read();if(n<0)return -1;b[off]=(byte)n;return 1;
                }
            },1));
            Future<String> video=null;
            try{
                assertTrue(entered.await(10,TimeUnit.SECONDS));
                assertThrows(LocalMediaStore.WriterBusy.class,()->storage.put(w,other,"jpg",new ByteArrayInputStream(new byte[]{42}),1));
                assertThrows(LocalMediaStore.WriterBusy.class,()->storage.findOriginal(w,other,1,"0".repeat(32),100));
                var videoStarted=new CountDownLatch(1);
                video=executor.submit(()->{videoStarted.countDown();return storage.put(w,other,"mp4",new ByteArrayInputStream(new byte[]{43}),1);});
                assertTrue(videoStarted.await(10,TimeUnit.SECONDS));
                try {video.get(150,TimeUnit.MILLISECONDS);throw new AssertionError("Video writer should wait");}
                catch(TimeoutException expected){}
            }finally{release.countDown();}
            assertNotNull(task.get(10,TimeUnit.SECONDS));
            assertNotNull(video.get(10,TimeUnit.SECONDS));
            String receipt=storage.put(w,other,"jpg",new ByteArrayInputStream(new byte[]{42}),1);
            assertEquals(other,storage.requireReference(w,other,"IMAGE",receipt).key());
        }finally{
            release.countDown();executor.shutdownNow();
            try(var walk=Files.walk(root)){for(Path p:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
    public static void main(String[] args)throws Exception{new MediaWriterContentionSmoke().classifyActualWriterContentionAndRecover();System.out.println("WRITER CONTENTION RECOVERY PASS");}
}
