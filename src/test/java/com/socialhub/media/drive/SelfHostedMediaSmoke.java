package com.socialhub.media.drive;

import com.socialhub.media.selfhost.LocalMediaStore;
import com.socialhub.media.selfhost.SelfHostedMedia;
import com.socialhub.media.selfhost.SelfHostedMediaGateway;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.*;
import javax.imageio.ImageIO;

public final class SelfHostedMediaSmoke {
    private static int checks;
    private static void check(boolean condition,String message){if(!condition)throw new AssertionError(message);checks++;}
    @FunctionalInterface interface Action{void run()throws Exception;}
    private static void reject(Action a,String message)throws Exception{
        try{a.run();}catch(IOException|IllegalArgumentException expected){checks++;return;}throw new AssertionError(message);
    }
    static final class MutableClock extends Clock {
        Instant now=Instant.now();
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId z){return this;}
        public Instant instant(){return now;}
    }
    private static void ffmpeg(Path output)throws Exception{
        var p=new ProcessBuilder("ffmpeg","-v","error","-nostdin","-f","lavfi","-i","testsrc2=size=320x240:rate=30","-t","1","-c:v","libx264","-threads","2","-pix_fmt","yuv420p",output.toString()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if(!p.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("Fixture timeout");}
        check(p.exitValue()==0,"real FFmpeg fixture");
    }
    private static String[] ticketParts(String url){
        var u=java.net.URI.create(url);
        String[] path=u.getPath().split("/");
        String[] query=u.getRawQuery().split("&");
        return new String[]{path[3],path[4],path[5],query[0].substring(4),query[1].substring(4)};
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory("sh-media-").toRealPath();
        var w=UUID.randomUUID();var other=UUID.randomUUID();String key="drive_v2_"+"a".repeat(64);
        byte[] secret=new byte[32];new java.security.SecureRandom().nextBytes(secret);
        var clock=new MutableClock();
        long reserve=2L*1024*1024*1024;
        String origin="https://media.example.invalid";
        try{
            var img=new BufferedImage(2000,1000,BufferedImage.TYPE_INT_ARGB);
            var g=img.createGraphics();g.setColor(java.awt.Color.RED);g.fillRect(0,0,1000,1000);g.dispose();
            var buffer=new ByteArrayOutputStream();ImageIO.write(img,"png",buffer);
            byte[] prepared=CompanyThreadsImageOptimizer.prepareLarge(buffer.toByteArray(),"image/png",1440,7_500_000);
            reject(()->CompanyThreadsImageOptimizer.prepareLarge(buffer.toByteArray(),"image/jpeg",1440,7_500_000),"declared MIME mismatch");
            var decoded=ImageIO.read(new ByteArrayInputStream(prepared));
            check(decoded.getWidth()==1440 && decoded.getHeight()==720,"aspect ratio, resize");
            check((decoded.getRGB(1180,320)&0xffffff)>0xf0f0f0,"alpha white background");
            String ref,vidRef; LocalMediaStore.Asset asset;
            Path tmpVideo=root.resolve("fixture.mp4"),normalized=root.resolve("normalized.mp4");
            ffmpeg(tmpVideo);
            if (CompanyThreadsLocalVideo.available()) {
                CompanyThreadsLocalVideo.prepare(tmpVideo,normalized,360);
                check("yuv420p".equals(CompanyThreadsLocalVideo.inspect(normalized).pixel()),"real video pixel validation");
            } else {
                Files.copy(tmpVideo,normalized);
                System.out.println("SKIP Linux FFmpeg normalization; testing storage with synthetic FFmpeg fixture");
            }
            try(var store=new LocalMediaStore(root,origin,secret,reserve,7_500_000,250_000_000,600,clock)){
                reject(()->new LocalMediaStore(root,origin,secret,reserve,7_500_000,250_000_000,600,clock),"second writer");
                ref=store.put(w,key,"jpg",new ByteArrayInputStream(prepared),prepared.length);
                check(ref.equals(store.put(w,key,"jpg",new ByteArrayInputStream(prepared),prepared.length)),"stable dedup");
                asset=store.requireReference(w,key,"IMAGE",ref);
                check(Arrays.equals(prepared,Files.readAllBytes(root.resolve(asset.relative()))),"exact image storage");
                String second=store.put(other,key,"jpg",new ByteArrayInputStream(prepared),prepared.length);
                check(!ref.equals(second),"tenant isolation");
                reject(()->store.requireReference(other,key,"IMAGE",ref),"cross tenant");
                reject(()->store.requireReference(w,"drive_v2_"+"b".repeat(64),"IMAGE",ref),"wrong key");
                reject(()->store.requireReference(w,key,"VIDEO",ref),"wrong type");
                reject(()->store.requireReference(w,key,"IMAGE",ref+"0"),"HMAC tamper");
                reject(()->store.put(w,key,"jpg",new ByteArrayInputStream(prepared),prepared.length-1),"oversized stream");
                reject(()->store.put(w,key,"jpg",new ByteArrayInputStream(prepared),prepared.length+1),"truncated stream");
                reject(()->store.put(w,"../bad","jpg",new ByteArrayInputStream(prepared),prepared.length),"traversal");
                reject(()->store.put(w,key,"jpg",new ByteArrayInputStream(prepared),7_500_001),"image policy");
                try(var in=Files.newInputStream(normalized)){vidRef=store.put(w,key,"mp4",in,Files.size(normalized));}
                var video=store.requireReference(w,key,"VIDEO",vidRef);
                check(Files.mismatch(normalized,root.resolve(video.relative()))==-1,"streamed video bytes");
                var ticket=ticketParts(store.ticket(w,key,"IMAGE",ref));
                check(store.authorizeFetch(ticket[0],ticket[1],ticket[2],ticket[3],ticket[4]).equals(asset),"valid signed fetch");
                reject(()->store.authorizeFetch(other.toString(),ticket[1],ticket[2],ticket[3],ticket[4]),"wrong tenant ticket");
                reject(()->store.authorizeFetch(ticket[0],ticket[1],ticket[2],ticket[3],"0".repeat(64)),"tampered signature");
                reject(()->store.authorizeFetch(ticket[0],ticket[1],"../x",ticket[3],ticket[4]),"path injection");
                clock.now=clock.now.plusSeconds(601);
                reject(()->store.authorizeFetch(ticket[0],ticket[1],ticket[2],ticket[3],ticket[4]),"expired");
                check(store.requireReference(w,key,"IMAGE",ref).equals(asset),"receipt remains valid after ticket expires");
                var renewed=ticketParts(store.ticket(w,key,"IMAGE",ref));
                check(store.authorizeFetch(renewed[0],renewed[1],renewed[2],renewed[3],renewed[4]).equals(asset),"renewed ticket");
                try(var paths=Files.walk(root)){check(paths.noneMatch(p->p.getFileName().toString().endsWith(".part")),"failed writes cleaned");}
            }
            Path abandoned=root.resolve(w.toString()).resolve(key).resolve(".incoming-stale.part");
            Files.writeString(abandoned,"old");Files.setLastModifiedTime(abandoned,FileTime.from(clock.now.minusSeconds(90000)));
            try(var store=new LocalMediaStore(root,origin,secret,reserve,7_500_000,250_000_000,600,clock)){
                check(!Files.exists(abandoned),"abandoned partial cleanup");
                check(store.requireReference(w,key,"IMAGE",ref).equals(asset),"final file preserved across restart");
                check(store.requireReference(w,key,"VIDEO",vidRef).type().equals("VIDEO"),"video preserved");
            }
            // Existing provider guard is unchanged for every legacy route. Managed
            // receipts only pass when the Company guard explicitly proves scope.
            var imageItem=new com.socialhub.threads.ThreadsPublishingService.MediaItem(UUID.randomUUID(),ref,"IMAGE");
            var videoItem=new com.socialhub.threads.ThreadsPublishingService.MediaItem(UUID.randomUUID(),vidRef,"VIDEO");
            var legacyItem=new com.socialhub.threads.ThreadsPublishingService.MediaItem(UUID.randomUUID(),
                    "https://res.cloudinary.com/example/image/upload/test.jpg","IMAGE");
            var mixed=List.of(imageItem,videoItem);
            com.socialhub.threads.ThreadsPublishingService.validateMedia(List.of(legacyItem),false);
            checks++;
            reject(()->com.socialhub.threads.ThreadsPublishingService.validateMedia(mixed,true),"legacy must reject managed");
            reject(()->com.socialhub.threads.ThreadsPublishingService.validateMedia(mixed,false,item->true),"legacy mixed guard");
            try(var scope=new LocalMediaStore(root,origin,secret,reserve,7_500_000,250_000_000,600,clock)){
                com.socialhub.threads.ThreadsPublishingService.validateMedia(mixed,true,item->{
                    try {scope.requireReference(w,key,item.sourceType(),item.publicUrl());return true;}
                    catch(IOException e){return false;}
                });
                checks++;
            }
            check(com.socialhub.threads.ThreadsPublishingService.mediaSnapshot(mixed).contains(ref),"immutable snapshot uses receipt, not expiring ticket");
            // Actual Spring controller method/headers (not live Nginx or HTTP security chain).
            var bean=new SelfHostedMedia(false,root.toString(),origin,Base64.getEncoder().encodeToString(secret),reserve,7_500_000,250_000_000,600);
            try{
                check(!bean.writes() && bean.valid(w,key,"IMAGE",ref),"read-only retention after flag off");
                var ticket=ticketParts(bean.ticket(w,key,"IMAGE",ref));
                var gateway=new SelfHostedMediaGateway(bean);
                var response=gateway.fetch(ticket[0],ticket[1],ticket[2],ticket[3],ticket[4]);
                check(response.getStatusCode().value()==200 && response.getHeaders().getFirst("X-Accel-Redirect").equals("/_socialhub_media_internal/"+asset.relative()),"gateway internal path");
                check(gateway.fetch(ticket[0],ticket[1],ticket[2],ticket[3],"invalid").getStatusCode().value()==404,"gateway rejects");
            }finally{bean.close();}
            try(var low=new LocalMediaStore(root,origin,secret,Long.MAX_VALUE/2,7_500_000,250_000_000,600,clock)){
                reject(()->low.put(w,key,"jpg",new ByteArrayInputStream(prepared),prepared.length),"disk guard");
            }
            System.out.println("SELF-HOSTED MEDIA: "+checks+" checks PASS");
        }finally{try(var paths=Files.walk(root)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
    }
}
