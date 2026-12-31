package com.socialhub.media.drive;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Bounded streaming sink. One network buffer at a time, never a whole-file byte array. */
final class BoundedVideoBody implements HttpResponse.BodySubscriber<Long>, AutoCloseable {
    private final FileChannel file;
    private final long expected;
    private final CompletableFuture<Long> body=new CompletableFuture<>();
    private Flow.Subscription subscription;
    private long written;
    private boolean closed;

    BoundedVideoBody(Path target,long expected) throws IOException {
        if(expected<12 || expected>CompanyMediaSizePolicy.THREADS_LOCAL_INPUT_MAX)
            throw new IllegalArgumentException("Invalid streaming video length");
        this.expected=expected;
        this.file=FileChannel.open(target,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING);
    }
    public CompletionStage<Long> getBody(){return body;}
    public synchronized void onSubscribe(Flow.Subscription s) {
        if(closed||subscription!=null){s.cancel();return;}
        subscription=s;s.request(1);
    }
    public synchronized void onNext(List<ByteBuffer> buffers) {
        if(closed)return;
        try {
            for(var buffer:buffers) {
                if(buffer.remaining()>expected-written)throw new IOException("Drive response exceeds planned size");
                while(buffer.hasRemaining()) {
                    int n=file.write(buffer);
                    if(n<=0)throw new IOException("Temporary video write stalled");
                    written+=n;
                }
            }
            subscription.request(1);
        }catch(IOException | RuntimeException e){fail(e);}
    }
    public synchronized void onError(Throwable e){fail(e);}
    public synchronized void onComplete(){
        if(closed)return;
        if(written!=expected){fail(new IOException("Drive response shorter than planned size"));return;}
        try {file.close();closed=true;body.complete(written);}
        catch(IOException e){fail(e);}
    }
    private void fail(Throwable e){
        if(closed)return;
        closed=true;
        if(subscription!=null)subscription.cancel();
        try{file.close();}catch(IOException ignored){}
        body.completeExceptionally(e);
    }
    public synchronized void close(){if(!closed) fail(new IOException("Video transfer closed"));}

    enum VerificationReason { INPUT_SIZE_CHANGED, INPUT_CHECKSUM_CHANGED, INPUT_SIGNATURE_MISMATCH }
    static final class VerificationFailure extends IOException {
        final VerificationReason reason;
        VerificationFailure(VerificationReason reason) {super(reason.name());this.reason=reason;}
    }

    static void verify(Path path,long expected,String md5) throws IOException {
        if(Files.size(path)!=expected)throw new VerificationFailure(VerificationReason.INPUT_SIZE_CHANGED);
        if(md5==null)throw new IOException("Missing video checksum");
        try(var in=Files.newInputStream(path)){
            MessageDigest digest=MessageDigest.getInstance("MD5");
            byte[] first=in.readNBytes(12);
            boolean signature=first.length==12 && first[4]=='f' && first[5]=='t' && first[6]=='y' && first[7]=='p';
            digest.update(first);
            byte[] buf=new byte[64*1024];
            int n;
            while((n=in.read(buf))!=-1)digest.update(buf,0,n);
            if(!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(md5))
                throw new VerificationFailure(VerificationReason.INPUT_CHECKSUM_CHANGED);
            if(!signature) throw new VerificationFailure(VerificationReason.INPUT_SIGNATURE_MISMATCH);
        }catch(NoSuchAlgorithmException e){throw new IllegalStateException("MD5 unavailable");}
    }
}
