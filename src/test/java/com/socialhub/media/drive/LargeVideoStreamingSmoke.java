package com.socialhub.media.drive;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.CompletionException;

public final class LargeVideoStreamingSmoke {
    private static final byte[] DATA={0,0,0,12,'f','t','y','p','m','p','4','2'};
    private static void check(boolean passed){if(!passed)throw new AssertionError();}
    private static class Subscription implements Flow.Subscription {
        boolean cancelled;
        long requested;
        public void request(long n){requested+=n;}
        public void cancel(){cancelled=true;}
    }
    private static void failed(BoundedVideoBody body){
        try{body.getBody().toCompletableFuture().join();throw new AssertionError("expected failure");}
        catch(CompletionException expected){}
    }
    public static void main(String[] args) throws Exception {
        var file=Files.createTempFile("streaming-smoke-", ".mp4");
        try {
            String checksum=HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(DATA));
            try(var body=new BoundedVideoBody(file,DATA.length)){
                var sub=new Subscription();body.onSubscribe(sub);
                body.onNext(List.of(ByteBuffer.wrap(DATA,0,5)));
                body.onNext(List.of(ByteBuffer.wrap(DATA,5,7)));
                body.onComplete();
                check(body.getBody().toCompletableFuture().join()==DATA.length);
                check(sub.requested==3 && !sub.cancelled);
                check(Arrays.equals(Files.readAllBytes(file),DATA));
                BoundedVideoBody.verify(file,DATA.length,checksum);
                try {BoundedVideoBody.verify(file,DATA.length,"0".repeat(32));throw new AssertionError();}
                catch(IOException expected){}
            }
            try(var body=new BoundedVideoBody(file,DATA.length)){
                var sub=new Subscription();body.onSubscribe(sub);
                body.onNext(List.of(ByteBuffer.wrap(new byte[DATA.length+1])));
                failed(body);check(sub.cancelled && Files.size(file)==0);
            }
            try(var body=new BoundedVideoBody(file,DATA.length)){
                var sub=new Subscription();body.onSubscribe(sub);
                body.onNext(List.of(ByteBuffer.wrap(DATA,0,5)));body.onComplete();
                failed(body);check(sub.cancelled);
            }
            try(var body=new BoundedVideoBody(file,DATA.length)){
                var sub=new Subscription();body.onSubscribe(sub);body.close();failed(body);check(sub.cancelled);
            }
            Files.write(file,new byte[DATA.length]);
            try {BoundedVideoBody.verify(file,DATA.length,checksum);throw new AssertionError();}
            catch(IOException expected){}
        }finally{Files.deleteIfExists(file);}
        System.out.println("LARGE VIDEO STREAMING SMOKE PASS");
    }
}
