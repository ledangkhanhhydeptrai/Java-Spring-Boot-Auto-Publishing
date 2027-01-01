package com.socialhub.media.drive;

import com.socialhub.media.selfhost.SelfHostedMedia;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

public final class SelfHostedOriginalVaultSmoke {
    private static int checks;
    private static final String KEY="drive_v2_"+"a".repeat(64);
    private static final String KEY2="drive_v2_"+"b".repeat(64);
    private static final UUID W=UUID.randomUUID(), OTHER=UUID.randomUUID();
    private static final String ORIGIN="https://media.example.invalid";
    private static final String SECRET=Base64.getEncoder().encodeToString(new byte[32]);
    private static void check(boolean b,String msg){if(!b)throw new AssertionError(msg);checks++;}
    interface Action{void run() throws Exception;}
    private static void rejects(Action a,String msg) throws Exception {
        try{a.run();throw new AssertionError("accepted "+msg);}
        catch(IOException expected){checks++;}
    }
    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    }
    private static String digest(Path path) throws Exception {
        var md=MessageDigest.getInstance("MD5");try(var in=Files.newInputStream(path)){
            byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)md.update(b,0,n);
        }return HexFormat.of().formatHex(md.digest());
    }
    private static SelfHostedMedia media(Path path,boolean write,long reserve) throws Exception {
        // Delivery video cap intentionally tiny, proving originals are independent.
        return new SelfHostedMedia(write,path.toString(),ORIGIN,SECRET,reserve,100,100,600);
    }
    private static void cleanup(Path root) throws Exception {
        try(var paths=Files.walk(root)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
    }
    private static final class Zeros extends InputStream {
        long remaining;
        Zeros(long n){remaining=n;}
        @Override public int read(){if(remaining==0)return -1;remaining--;return 0;}
        @Override public int read(byte[] b,int off,int len){
            if(remaining==0)return -1;int n=(int)Math.min(remaining,len);
            Arrays.fill(b,off,off+n,(byte)0);remaining-=n;return n;
        }
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("socialhub-original-test-").toRealPath();
        long reserve=2L*1024*1024*1024;
        byte[] input=new byte[4096];new Random(42).nextBytes(input);
        String md5=digest(input);
        try{
            Path archived,stale,fresh;
            try(var m=media(root,true,reserve)){
                check(m.findOriginal(W,KEY,input.length,md5)==null,"missing source");
                archived=m.putOriginal(W,KEY,new ByteArrayInputStream(input),input.length,md5);
                check(Arrays.equals(input,Files.readAllBytes(archived)),"byte exact");
                check(archived.startsWith(root.resolve(".originals")),"private namespace");
                check(m.findOriginal(W,KEY,input.length,md5).equals(archived),"idempotent reuse");
                check(m.findOriginal(OTHER,KEY,input.length,md5)==null,"tenant isolation");
                check(m.findOriginal(W,KEY2,input.length,md5)==null,"revision isolation");
                rejects(()->m.putOriginal(W,KEY2,new ByteArrayInputStream(input),input.length,"0".repeat(32)),"checksum");
                rejects(()->m.putOriginal(W,KEY2,new ByteArrayInputStream(input),input.length-1,md5),"size");
                rejects(()->m.findOriginal(W,KEY,input.length+1,md5),"wrong size");
                rejects(()->m.findOriginal(W,KEY,input.length,"0".repeat(32)),"wrong checksum");
                rejects(()->m.findOriginal(W,"../x",input.length,md5),"path traversal");
                rejects(()->m.ticket(W,KEY,"VIDEO",ORIGIN+"/socialhub-media-v1/ref/.originals/"+W+"/"+KEY+"/original.bin"),"original public reference");
                rejects(()->m.fetch(W.toString(),KEY,"original.bin","9999999999","0".repeat(64)),"original fetch");
                rejects(()->m.putVideo(W,KEY2,archived,input.length),"delivery cap unchanged");
                check(Files.size(archived)==input.length,"source not deleted by delivery rejection");
                var cap=SelfHostedMedia.class.getDeclaredMethod("originalMaxBytes",long.class);
                cap.setAccessible(true);
                cap.invoke(m,100L);
                rejects(()->m.findOriginal(W,KEY,input.length,md5),"configured original cap");
                check(Files.exists(archived),"configuration does not delete bytes");
                cap.invoke(m,8L*1024*1024*1024);
                if(Files.getFileStore(root).supportsFileAttributeView("posix")){
                    check(Files.getPosixFilePermissions(archived).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")),"private file");
                    check(Files.getPosixFilePermissions(root.resolve(".originals")).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")),"private directory");
                }
                stale=Files.createFile(archived.getParent().resolve(".incoming-stale.part"));
                Files.setLastModifiedTime(stale,FileTime.from(Instant.now().minusSeconds(90000)));
                fresh=Files.createFile(archived.getParent().resolve(".incoming-fresh.part"));
            }
            try(var m=media(root,true,reserve)){
                check(!Files.exists(stale)&&Files.exists(fresh),"cleanup stale staging only");
                check(Arrays.equals(input,Files.readAllBytes(archived)),"preserve original across restart");
                if(args.length>0 && args[0].equals("--large")){
                    long bytes=251_000_001L;
                    var md=MessageDigest.getInstance("MD5");
                    try(var z=new Zeros(bytes)){byte[] b=new byte[65536];int n;while((n=z.read(b))!=-1)md.update(b,0,n);}
                    String expected=HexFormat.of().formatHex(md.digest());
                    var big=m.putOriginal(W,KEY2,new Zeros(bytes),bytes,expected);
                    check(Files.size(big)==bytes && digest(big).equals(expected),"real 251MB streaming archive");
                    check(m.findOriginal(W,KEY2,bytes,expected).equals(big),"large reuse");
                }
                // Real long video through archive then unchanged publishing policy.
                if(CompanyThreadsLocalVideo.available()){
                    Path longVideo=root.resolve("fixture.mp4");
                    var process=new ProcessBuilder("/usr/bin/ffmpeg","-hide_banner","-loglevel","error","-y",
                            "-f","lavfi","-i","color=c=black:s=64x64:r=24:d=301","-c:v","libx264","-preset","ultrafast","-pix_fmt","yuv420p",longVideo.toString())
                            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                    if(!process.waitFor(60,java.util.concurrent.TimeUnit.SECONDS)){process.destroyForcibly();throw new AssertionError("fixture timeout");}
                    check(process.exitValue()==0,"real 301 second fixture");
                    String longMd5=digest(longVideo),longKey="drive_v2_"+"c".repeat(64);
                    long n=Files.size(longVideo);
                    Path saved;try(var in=Files.newInputStream(longVideo)){saved=m.putOriginal(W,longKey,in,n,longMd5);}
                    try{CompanyThreadsLocalVideo.prepare(saved,root.resolve("output.mp4"),60);throw new AssertionError("long publish allowed");}
                    catch(CompanyThreadsLocalVideo.Rejected e){check(e.reason==CompanyThreadsLocalVideo.Reason.VIDEO_DURATION_EXCEEDED,"platform duration hold");}
                    check(Files.size(saved)==n && digest(saved).equals(longMd5),"301s original fully retained");
                    check(!Files.exists(root.resolve("output.mp4")),"no truncated derivative");
                }else System.out.println("FFmpeg unavailable: real duration case skipped");
            }
            try(var m=media(root,false,reserve)){rejects(()->m.putOriginal(W,KEY2,new ByteArrayInputStream(input),input.length,md5),"disabled writes");}
            try(var m=media(root,true,Long.MAX_VALUE/2)){
                rejects(()->m.putOriginal(OTHER,KEY,new ByteArrayInputStream(input),input.length,md5),"disk reserve");
                rejects(()->m.requireOriginalVideoSpace(root,input.length,100),"scratch/vault preflight reserve");
            }
            var legacy=new DriveMediaPlan.Limits(20,100,4,10L<<20,50L<<20,250L<<20);
            check(CompanyMediaSizePolicy.localThreads(2048,legacy).maxVideo()==2L*1024*1024*1024,"legacy unchanged");
            check(CompanyMediaSizePolicy.localThreads(8192,legacy,true).maxVideo()==8L*1024*1024*1024,"selfhost configurable input");
            check(CompanyMediaSizePolicy.localThreads(8192,legacy,true).maxTotal()==8L*1024*1024*1024,"bounded plan");
            try{CompanyMediaSizePolicy.localThreads(8192,legacy,false);throw new AssertionError("legacy widened");}catch(IllegalArgumentException expected){checks++;}
            try{CompanyMediaSizePolicy.localThreads(8193,legacy,true);throw new AssertionError("unbounded input");}catch(IllegalArgumentException expected){checks++;}
            System.out.println("SELF-HOSTED PRIVATE ORIGINAL VAULT: "+checks+" checks PASS");
        }finally{cleanup(root);}
    }
}
