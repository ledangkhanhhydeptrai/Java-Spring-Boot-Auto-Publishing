package com.socialhub.media.selfhost;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.Semaphore;

/** Immutable workspace-bound receipts are NOT public delivery URLs. Only short-lived fetch tickets are served. */
public final class LocalMediaStore implements AutoCloseable {
    private static final String KEY = "drive_v2_[a-f0-9]{64}";
    private static final String HASH = "[a-f0-9]{64}";
    public static final String PREFIX = "/socialhub-media-v1";
    private final Path root;
    private final String origin;
    private final byte[] secret;
    private final long reserve, imageCap, videoCap, ttl;
    private final Clock clock;
    private final OriginalMediaVault originals;
    private final Semaphore writer = new Semaphore(1);
    private final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.nio.channels.FileChannel ownerChannel;
    private final java.nio.channels.FileLock ownerLock;
    public static final class WriterBusy extends IOException {
        public WriterBusy(){super("Media writer busy");}
    }
    public record Asset(UUID workspace, String key, String hash, String ext) {
        public Asset {
            if(workspace==null || key==null || !key.matches(KEY) || hash==null || !hash.matches(HASH)
                    || !Set.of("jpg","mp4").contains(ext)) throw new IllegalArgumentException("Invalid media identity");
        }
        public String relative(){return workspace+"/"+key+"/"+hash+"."+ext;}
        public String type(){return ext.equals("jpg")?"IMAGE":"VIDEO";}
    }
    public LocalMediaStore(Path root, String origin, byte[] secret, long reserve, long imageCap, long videoCap, long ttl, Clock clock) throws IOException {
        URI u=URI.create(origin);
        if(!"https".equals(u.getScheme()) || u.getHost()==null || u.getUserInfo()!=null || u.getPort()!=-1
                || !"".equals(u.getRawPath()) || u.getRawQuery()!=null || u.getRawFragment()!=null
                || !u.getHost().matches("[a-z0-9.-]+") || !origin.equals("https://"+u.getHost())
                || secret.length<32 || reserve<2L*1024*1024*1024 || imageCap<1 || imageCap>7_500_000L
                || videoCap<1 || videoCap>250_000_000L || ttl<300 || ttl>86400)
            throw new IllegalArgumentException("Invalid self-hosted policy");
        this.root=root.toAbsolutePath().normalize();
        if(!Files.isDirectory(this.root,LinkOption.NOFOLLOW_LINKS) || !this.root.toRealPath().equals(this.root))
            throw new IOException("Media root must be an existing private real directory");
        this.origin=origin;this.secret=secret.clone();this.reserve=reserve;this.imageCap=imageCap;this.videoCap=videoCap;this.ttl=ttl;this.clock=clock;
        originals=new OriginalMediaVault(this.root,reserve,clock);
        // Single writer JVM per root. Nginx uses a read-only mount and never opens this lock.
        ownerChannel=java.nio.channels.FileChannel.open(this.root.resolve(".writer.lock"),
                StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
        java.nio.channels.FileLock acquired=null;
        try {
            acquired=ownerChannel.tryLock();
            if(acquired==null)throw new IOException("Media root already in use");
            cleanupStaging();
            originals.cleanupStaging();
        }catch(IOException|RuntimeException e){
            if(acquired!=null)acquired.release();
            ownerChannel.close();throw new IOException("Media storage startup failed",e);
        }
        ownerLock=acquired;
    }
    /** Only abandoned staging files; NEVER delete completed files or referenced media. */
    private void cleanupStaging() throws IOException {
        long boundary=clock.millis()-86400000L;
        try(var workspaces=Files.newDirectoryStream(root)){
            for(Path workspace:workspaces){
                if(!Files.isDirectory(workspace,LinkOption.NOFOLLOW_LINKS))continue;
                try{if(!UUID.fromString(workspace.getFileName().toString()).toString().equals(workspace.getFileName().toString()))continue;}
                catch(IllegalArgumentException e){continue;}
                try(var keys=Files.newDirectoryStream(workspace)){
                    for(Path key:keys){
                        if(!key.getFileName().toString().matches(KEY)||!Files.isDirectory(key,LinkOption.NOFOLLOW_LINKS))continue;
                        try(var staging=Files.newDirectoryStream(key,".incoming-*.part")){
                            for(Path p:staging)if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)
                                    && Files.getLastModifiedTime(p,LinkOption.NOFOLLOW_LINKS).toMillis()<boundary)Files.deleteIfExists(p);
                        }
                    }
                }
            }
        }
    }
    @Override public void close() throws IOException {
        // Spring shuts down requests/workers before bean destruction; wait for in-flight copy.
        if(!closed.compareAndSet(false,true))return;
        writer.acquireUninterruptibly();
        try{ownerLock.release();}finally{ownerChannel.close();}
    }
    /** Conservatively reserve both scratch and vault copies even if OS reports
     * different FileStores (container overlay and bind mounts can share a backing disk).
     * Per-copy checks remain authoritative; other disk writers can still consume space. */
    void requireOriginalVideoSpace(Path scratch,long downloadBytes,long outputBytes) throws IOException {
        if(downloadBytes<0||outputBytes<0)throw new IOException("Invalid scratch budget");
        var disk=Files.getFileStore(root);
        var temp=Files.getFileStore(scratch);
        long scratchNeed=Math.addExact(downloadBytes,outputBytes);
        long need=Math.addExact(reserve,Math.addExact(scratchNeed,scratchNeed));
        if(disk.getUsableSpace()<need || temp.getUsableSpace()<Math.addExact(2L*1024*1024*1024,scratchNeed))
            throw new IOException("Original scratch disk reserve");
    }
    /** No delivery URL can be created from the private vault. */
    Path findOriginal(UUID workspace,String key,long bytes,String checksum,long max) throws IOException {
        if(closed.get())throw new IOException("Media store closed");
        if(!writer.tryAcquire())throw new WriterBusy();
        try{if(closed.get())throw new IOException("Media store closed");return originals.find(workspace,key,bytes,checksum,max);}
        finally{writer.release();}
    }
    Path putOriginal(UUID workspace,String key,InputStream in,long bytes,String checksum,long max) throws IOException {
        if(closed.get())throw new IOException("Media store closed");
        if(!writer.tryAcquire())throw new WriterBusy();
        try{if(closed.get())throw new IOException("Media store closed");return originals.put(workspace,key,in,bytes,checksum,max);}
        finally{writer.release();}
    }
    public long imageCap(){return imageCap;}
    public long videoCap(){return videoCap;}
    public String origin(){return origin;}
    private String mac(String value) {
        try {
            Mac m=Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(secret,"HmacSHA256"));
            return HexFormat.of().formatHex(m.doFinal(value.getBytes(StandardCharsets.US_ASCII)));
        } catch(GeneralSecurityException e){throw new IllegalStateException("HMAC unavailable");}
    }
    private boolean matches(String value,String signature) {
        return signature!=null && signature.matches(HASH) && MessageDigest.isEqual(mac(value).getBytes(StandardCharsets.US_ASCII),signature.getBytes(StandardCharsets.US_ASCII));
    }
    private Path directory(UUID workspace,String key,boolean create) throws IOException {
        if(workspace==null || key==null || !key.matches(KEY)) throw new IOException("Invalid media scope");
        Path next=root;
        for(String segment:List.of(workspace.toString(),key)){
            next=next.resolve(segment);
            if(create) try{Files.createDirectory(next);}catch(FileAlreadyExistsException ignored){}
            if(!Files.isDirectory(next,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid media directory");
        }
        return next;
    }
    private Path verified(Asset asset) throws IOException {
        Path file=directory(asset.workspace(),asset.key(),false).resolve(asset.hash()+"."+asset.ext());
        if(closed.get() || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Media unavailable");
        long n=Files.size(file);
        if(n<1 || n>cap(asset.ext())) throw new IOException("Media size invalid");
        return file;
    }
    private long cap(String ext){return switch(ext){case "jpg"->imageCap;case "mp4"->videoCap;default->throw new IllegalArgumentException("Invalid media extension");};}
    /** Caller must have already checked source authorization, revision and prepared output. */
    public String put(UUID workspace,String key,String ext,InputStream source,long expected) throws IOException {
        if(expected<1 || expected>cap(ext)) throw new IOException("Media output exceeds policy");
        if(closed.get())throw new IOException("Media store closed");
        // A verified encoded video is expensive to recreate. Allow a short,
        // interruptible wait for the single storage writer, never a second writer.
        boolean acquired;
        try { acquired="mp4".equals(ext)?writer.tryAcquire(15,java.util.concurrent.TimeUnit.SECONDS):writer.tryAcquire(); }
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new InterruptedIOException("Media writer wait interrupted");}
        if(!acquired)throw new WriterBusy();
        Path temp=null;
        try {
            if(closed.get())throw new IOException("Media store closed");
            Path dir=directory(workspace,key,true);
            if(Files.getFileStore(dir).getUsableSpace()<Math.addExact(reserve,expected)) throw new IOException("Media disk reserve");
            temp=Files.createTempFile(dir,".incoming-",".part");
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[64*1024]; long count=0;
            try(var out=Files.newOutputStream(temp)){
                int n;
                while((n=source.read(buffer))!=-1){
                    if(Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Media store interrupted");
                    if(n==0) continue;
                    count+=n;
                    if(count>expected || Files.getFileStore(dir).getUsableSpace()<reserve+n) throw new IOException("Media stream budget");
                    digest.update(buffer,0,n);out.write(buffer,0,n);
                }
            }
            if(count!=expected) throw new IOException("Media stream size mismatch");
            // The Nginx read-only bind mount must share the media directory's group.
            if(Files.getFileStore(temp).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(temp,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
            try(var channel=java.nio.channels.FileChannel.open(temp,StandardOpenOption.WRITE)){channel.force(true);}
            Asset asset=new Asset(workspace,key,HexFormat.of().formatHex(digest.digest()),ext);
            Path dest=dir.resolve(asset.hash()+"."+ext);
            // Atomic hard-link publication does not replace an existing file, even across JVMs.
            try{Files.createLink(dest,temp);}catch(FileAlreadyExistsException e){
                if(!Files.isRegularFile(dest,LinkOption.NOFOLLOW_LINKS) || Files.size(dest)!=expected || !hashFile(dest).equals(asset.hash()))
                    throw new IOException("Conflicting media asset");
            }
            // No final-file deletion; persisted receipts must remain valid until reference inventory is proven.
            return reference(asset);
        } catch(NoSuchAlgorithmException e){throw new IOException("Digest unavailable");}
        finally {try{if(temp!=null) Files.deleteIfExists(temp);}finally{writer.release();}}
    }
    private static String hashFile(Path p) throws IOException {
        try(var in=Files.newInputStream(p)){
            var d=MessageDigest.getInstance("SHA-256");byte[] b=new byte[65536];int n;
            while((n=in.read(b))!=-1) if(n>0)d.update(b,0,n);
            return HexFormat.of().formatHex(d.digest());
        }catch(NoSuchAlgorithmException e){throw new IOException("Digest unavailable");}
    }
    private String reference(Asset a){return origin+PREFIX+"/ref/"+a.relative()+"/"+mac("ref|"+a.relative());}
    public boolean looksManaged(String url){return url!=null && url.startsWith(origin+PREFIX+"/ref/");}
    public Asset requireReference(UUID workspace,String key,String type,String url) throws IOException {
        if(!looksManaged(url)) throw new IOException("Not a managed receipt");
        String relative=url.substring((origin+PREFIX+"/ref/").length());
        String[] s=relative.split("/",-1);
        if(s.length!=4 || !s[0].equals(workspace.toString()) || (key!=null && !key.equals(s[1]))) throw new IOException("Media scope mismatch");
        Asset a=parse(s[0],s[1],s[2]);
        if(!a.type().equals(type) || !matches("ref|"+a.relative(),s[3]) || !reference(a).equals(url)) throw new IOException("Invalid media receipt");
        verified(a);return a;
    }
    private static Asset parse(String workspace,String key,String file) throws IOException {
        try{
            UUID w=UUID.fromString(workspace);
            if(!w.toString().equals(workspace) || !file.matches(HASH+"[.](jpg|mp4)")) throw new IllegalArgumentException();
            return new Asset(w,key,file.substring(0,64),file.substring(65));
        }catch(RuntimeException e){throw new IOException("Invalid media identity");}
    }
    public String ticket(UUID workspace,String key,String type,String ref) throws IOException {
        Asset a=requireReference(workspace,key,type,ref);
        long exp=Math.addExact(clock.instant().getEpochSecond(),ttl);
        return origin+PREFIX+"/fetch/"+a.relative()+"?exp="+exp+"&sig="+mac("fetch|"+a.relative()+"|"+exp);
    }
    public Asset authorizeFetch(String workspace,String key,String file,String expiry,String signature) throws IOException {
        Asset a=parse(workspace,key,file);
        if(expiry==null || !expiry.matches("[1-9][0-9]{0,11}")) throw new IOException("Invalid ticket");
        long exp=Long.parseLong(expiry),now=clock.instant().getEpochSecond();
        if(exp<=now || exp-now>86400 || !matches("fetch|"+a.relative()+"|"+exp,signature)) throw new IOException("Invalid ticket");
        verified(a);return a;
    }
}
