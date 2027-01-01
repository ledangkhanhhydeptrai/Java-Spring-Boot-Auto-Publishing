package com.socialhub.media.selfhost;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;

@Component
public final class SelfHostedMedia implements AutoCloseable {
    private final LocalMediaStore store;
    private final boolean writeEnabled;
    // Independent storage policy; no connection to platform delivery duration/size.
    private long originalMaxBytes=8L*1024*1024*1024;
    @Value("${app.media.self-hosted.original-max-bytes:8589934592}")
    void originalMaxBytes(long max){
        if(max<1||max>Long.MAX_VALUE/2)throw new IllegalArgumentException("Invalid original storage cap");
        originalMaxBytes=max;
    }
    public long originalMaxBytes(){return originalMaxBytes;}
    public void requireOriginalVideoSpace(Path scratch,long download,long output) throws IOException {
        if(!writes())throw new IOException("Media writes disabled");
        store.requireOriginalVideoSpace(scratch,download,output);
    }
    public Path findOriginal(UUID w,String key,long bytes,String checksum) throws IOException {
        if(!writes())throw new IOException("Media writes disabled");
        return store.findOriginal(w,key,bytes,checksum,originalMaxBytes);
    }
    public Path putOriginal(UUID w,String key,InputStream in,long bytes,String checksum) throws IOException {
        if(!writes())throw new IOException("Media writes disabled");
        return store.putOriginal(w,key,in,bytes,checksum,originalMaxBytes);
    }
    public SelfHostedMedia(@Value("${app.media.self-hosted.write-enabled:false}") boolean writeEnabled,
            @Value("${app.media.self-hosted.root:}") String root,
            @Value("${app.media.self-hosted.origin:}") String origin,
            @Value("${app.media.self-hosted.signing-key-base64:}") String secret,
            @Value("${app.media.self-hosted.disk-reserve-bytes:4294967296}") long reserve,
            @Value("${app.media.self-hosted.threads-image-max-bytes:7500000}") long imageCap,
            @Value("${app.media.self-hosted.threads-video-max-bytes:250000000}") long videoCap,
            @Value("${app.media.self-hosted.ticket-seconds:7200}") long ttl) throws IOException {
        this.writeEnabled=writeEnabled;
        if(root.isBlank() && origin.isBlank() && secret.isBlank() && !writeEnabled) store=null;
        else {
            if(root.isBlank()||origin.isBlank()||secret.isBlank())throw new IllegalArgumentException("Incomplete self-hosted settings");
            store=new LocalMediaStore(Path.of(root),origin,Base64.getDecoder().decode(secret),reserve,imageCap,videoCap,ttl,Clock.systemUTC());
        }
    }
    @jakarta.annotation.PreDestroy
    @Override
    public void close() throws IOException {if(store!=null)store.close();}
    public boolean writes(){return writeEnabled;}
    public boolean configured(){return store!=null;}
    public boolean looksManaged(String url){return store!=null && store.looksManaged(url);}
    public boolean valid(UUID w,String key,String type,String url){
        if(!looksManaged(url))return false;
        try{store.requireReference(w,key,type,url);return true;}catch(IOException|RuntimeException e){return false;}
    }
    public String putImage(UUID w,String key,byte[] jpeg) throws IOException {
        if(!writes()) throw new IOException("Media writes disabled");
        if(jpeg.length<3 || (jpeg[0]&255)!=255 || (jpeg[1]&255)!=216 || (jpeg[2]&255)!=255) throw new IOException("Invalid JPEG output");
        try(var in=new ByteArrayInputStream(jpeg)){return store.put(w,key,"jpg",in,jpeg.length);}
    }
    public String putVideo(UUID w,String key,Path file,long bytes) throws IOException {
        if(!writes())throw new IOException("Media writes disabled");
        try(var in=Files.newInputStream(file)){return store.put(w,key,"mp4",in,bytes);}
    }
    public long imageCap(){return store.imageCap();}
    public String ticket(UUID w,String key,String type,String url) throws IOException {return store.ticket(w,key,type,url);}
    public LocalMediaStore.Asset fetch(String w,String key,String file,String exp,String sig) throws IOException {
        if(store==null)throw new IOException("Disabled");
        return store.authorizeFetch(w,key,file,exp,sig);
    }
}
