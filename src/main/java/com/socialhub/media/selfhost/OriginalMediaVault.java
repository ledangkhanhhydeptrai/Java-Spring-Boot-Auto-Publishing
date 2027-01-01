package com.socialhub.media.selfhost;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Clock;
import java.util.*;

/** Private, immutable source bytes. No URL, fetch ticket, publishing receipt or platform policy.
 * All calls run under LocalMediaStore's exclusive writer/owner lock. */
final class OriginalMediaVault {
    private static final String KEY="drive_v2_[a-f0-9]{64}";
    private final Path root;
    private final long reserve;
    private final Clock clock;

    OriginalMediaVault(Path mediaRoot,long reserve,Clock clock) {
        this.root=mediaRoot.resolve(".originals");
        this.reserve=reserve;
        this.clock=clock;
    }
    private static void privateDirectory(Path p,boolean create) throws IOException {
        if(create) try {
            if(Files.getFileStore(p.getParent()).supportsFileAttributeView("posix"))
                Files.createDirectory(p,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectory(p);
        } catch(FileAlreadyExistsException ignored){}
        if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid original directory");
        if(Files.getFileStore(p).supportsFileAttributeView("posix")
                && !Files.getPosixFilePermissions(p,LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------")))
            throw new IOException("Original directory is not private");
    }
    private Path directory(UUID workspace,String key,boolean create) throws IOException {
        if(workspace==null||key==null||!key.matches(KEY))throw new IOException("Invalid original scope");
        Path p=root;
        for(String part:List.of(".originals",workspace.toString(),key)){
            if(!part.equals(".originals"))p=p.resolve(part);
            if(!create&&!Files.exists(p,LinkOption.NOFOLLOW_LINKS))return null;
            privateDirectory(p,create);
        }
        return p;
    }
    private static MessageDigest md5() throws IOException {
        try{return MessageDigest.getInstance("MD5");}
        catch(NoSuchAlgorithmException e){throw new IOException("Original checksum unavailable",e);}
    }
    private static void policy(long size,String md5,long max) throws IOException {
        if(size<1||max<1||size>max||md5==null||!md5.matches("(?i)[a-f0-9]{32}"))
            throw new IOException("Original exceeds storage policy or lacks checksum");
    }
    // Local regular-file operations are bounded by bytes and a cooperative deadline.
    private static final long IO_BUDGET_NANOS=java.util.concurrent.TimeUnit.MINUTES.toNanos(10);
    private static void checkBudget(long start) throws InterruptedIOException {
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Original media interrupted");
        if(System.nanoTime()-start>=IO_BUDGET_NANOS)throw new InterruptedIOException("Original media I/O deadline");
    }
    private static void verify(Path file,long expected,String checksum) throws IOException {
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)!=expected)
            throw new IOException("Original size or path mismatch");
        var digest=md5();
        long start=System.nanoTime();
        try(var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){
            byte[] buffer=new byte[64*1024];int n;long copied=0;
            while((n=in.read(buffer))!=-1){
                checkBudget(start);copied+=n;
                if(copied>expected)throw new IOException("Original size mismatch");
                digest.update(buffer,0,n);
            }
            if(copied!=expected||!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(checksum))
                throw new IOException("Original checksum mismatch");
        }
    }
    Path find(UUID workspace,String key,long expected,String checksum,long max) throws IOException {
        policy(expected,checksum,max);
        Path d=directory(workspace,key,false);
        if(d==null)return null;
        Path dest=d.resolve("original.bin");
        if(!Files.exists(dest,LinkOption.NOFOLLOW_LINKS))return null;
        verify(dest,expected,checksum);
        return dest;
    }
    Path put(UUID workspace,String key,InputStream source,long expected,String checksum,long max) throws IOException {
        policy(expected,checksum,max);
        Path existing=find(workspace,key,expected,checksum,max);
        if(existing!=null)return existing;
        Path d=directory(workspace,key,true),temp=null;
        if(expected>Long.MAX_VALUE-reserve||Files.getFileStore(d).getUsableSpace()<reserve+expected)
            throw new IOException("Original disk reserve");
        try{
            temp=Files.createTempFile(d,".incoming-",".part");
            if(Files.getFileStore(temp).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(temp,PosixFilePermissions.fromString("rw-------"));
            var digest=md5();
            byte[] buffer=new byte[64*1024];long copied=0;
            long start=System.nanoTime();
            try(var out=Files.newOutputStream(temp,LinkOption.NOFOLLOW_LINKS)){
                int n;
                while((n=source.read(buffer))!=-1){
                    checkBudget(start);
                    if(n==0)continue;
                    if(n>expected-copied||Files.getFileStore(d).getUsableSpace()<reserve+n)
                        throw new IOException("Original stream budget");
                    copied+=n;digest.update(buffer,0,n);out.write(buffer,0,n);
                }
            }
            if(copied!=expected||!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(checksum))
                throw new IOException("Original download checksum or length mismatch");
            try(var ch=FileChannel.open(temp,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){ch.force(true);}
            Path dest=d.resolve("original.bin");
            try{Files.createLink(dest,temp);}catch(FileAlreadyExistsException e){verify(dest,expected,checksum);}
            return dest;
        }finally{if(temp!=null)Files.deleteIfExists(temp);}
    }
    /** Only staging files older than 24h; completed source bytes are never deleted. */
    void cleanupStaging() throws IOException {
        if(!Files.exists(root,LinkOption.NOFOLLOW_LINKS))return;
        privateDirectory(root,false);
        long boundary=clock.millis()-86400000L;
        try(var workspaces=Files.newDirectoryStream(root)){
            for(Path w:workspaces){
                try{if(!UUID.fromString(w.getFileName().toString()).toString().equals(w.getFileName().toString()))continue;}
                catch(IllegalArgumentException e){continue;}
                if(!Files.isDirectory(w,LinkOption.NOFOLLOW_LINKS))continue;
                privateDirectory(w,false);
                try(var keys=Files.newDirectoryStream(w)){
                    for(Path key:keys){
                        if(!key.getFileName().toString().matches(KEY)||!Files.isDirectory(key,LinkOption.NOFOLLOW_LINKS))continue;
                        privateDirectory(key,false);
                        try(var parts=Files.newDirectoryStream(key,".incoming-*.part")){
                            for(Path p:parts)if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)
                                    && Files.getLastModifiedTime(p,LinkOption.NOFOLLOW_LINKS).toMillis()<boundary)Files.deleteIfExists(p);
                        }
                    }
                }
            }
        }
    }
}
