package com.socialhub.media.drive;
import java.util.*;
import java.security.MessageDigest;
import static com.socialhub.media.drive.DriveMediaPlan.*;

public class DriveMediaPlanCheck {
    static final String ROOT="root_123456789", SUB="sub_1234567890", IMG="image_12345678", VID="video_12345678", DOC="document_12345", SHORT="shortcut_12345";
    static final String ROOT_URL="https://drive.google.com/drive/u/0/folders/"+ROOT+"?resourcekey=0-Abc";
    static final String IMG_URL="https://drive.google.com/file/d/"+IMG+"/view";
    static final String DIRECT="https://res.cloudinary.com/demo/video/upload/v1/example.mp4";
    static final byte[] JPG={(byte)255,(byte)216,(byte)255,1};
    static final byte[] MP4={0,0,0,12,'f','t','y','p','i','s','o','m'};
    static int passed;
    static String md5(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));}catch(Exception e){throw new RuntimeException(e);}}
    static FileInfo folder(String id,String name){return new FileInfo(id,null,name,FOLDER,-1,"1",null,false,false,null);}
    static FileInfo media(String id,String name,String mime,byte[] bytes,String version){return new FileInfo(id,null,name,mime,bytes.length,version,md5(bytes),true,false,null);}
    static final Limits LIMITS=new Limits(100,1000,10,10*1024*1024,50*1024*1024,250*1024*1024);
    static class Fake implements Drive {
        Map<String,FileInfo> files=new HashMap<>(); Map<String,List<FileInfo>> kids=new HashMap<>();
        Fake(){files.put(ROOT,folder(ROOT,"root"));files.put(SUB,folder(SUB,"sub"));files.put(IMG,media(IMG,"a.jpg","image/jpeg",JPG,"1"));files.put(VID,media(VID,"b.mp4","video/mp4",MP4,"2"));files.put(DOC,new FileInfo(DOC,null,"guide.pdf","application/pdf",10,"1",null,true,false,null));kids.put(ROOT,List.of(files.get(SUB),files.get(IMG),files.get(DOC)));kids.put(SUB,List.of(files.get(VID),files.get(IMG)));}
        public FileInfo get(String id,String key){if(!files.containsKey(id))throw new IllegalArgumentException("not found");return files.get(id);}
        public List<FileInfo> children(FileInfo f){return kids.getOrDefault(f.id(),List.of());}
        Plan plan(String a,String b){return DriveMediaPlan.plan(a,b,Set.of(ROOT,IMG),this,LIMITS);}
    }
    static void check(boolean x,String name){if(!x)throw new AssertionError(name);passed++;System.out.println("PASS "+name);}
    static void reject(Runnable r,String name){try{r.run();throw new AssertionError("accepted "+name);}catch(IllegalArgumentException|IllegalStateException e){passed++;System.out.println("PASS "+name);}}
    public static void main(String[] args){
        Fake f=new Fake();
        check(parse(ROOT_URL).id().equals(ROOT)&&parse(ROOT_URL).key().equals("0-Abc"),"folder and resource key");
        check(parse(IMG_URL).id().equals(IMG),"single file");
        check(parse("https://drive.google.com/open?id="+IMG).id().equals(IMG),"open URL");
        check(parse("https://drive.google.com/uc?id="+IMG).id().equals(IMG),"download URL");
        check(parse(DIRECT).type().equals("VIDEO"),"direct Cloudinary video");
        check(parse("https://res.cloudinary.com/demo/image/upload/test.jpg").type().equals("IMAGE"),"direct Cloudinary image");
        Plan p=f.plan(ROOT_URL+"\n"+IMG_URL,DIRECT);
        check(p.assets().size()==3,"mixed folder, nested folder and duplicate file");
        check(p.assets().stream().map(Asset::type).toList().equals(List.of("IMAGE","VIDEO","VIDEO")),"deterministic D/E media order");
        check(p.ignored().size()==1&&p.bytes()==JPG.length+MP4.length,"non-media reported and byte total");
        check(p.fingerprint().equals(f.plan(ROOT_URL+"\n"+IMG_URL,DIRECT).fingerprint()),"stable fingerprint");
        UUID ws=UUID.randomUUID();check(assetKey(ws,p.assets().getFirst()).equals(assetKey(ws,p.assets().getFirst())),"stable asset ID");
        check(!assetKey(ws,p.assets().getFirst()).equals(assetKey(UUID.randomUUID(),p.assets().getFirst())),"workspace isolation");
        validateBytes(p.assets().getFirst(),JPG); validateBytes(p.assets().get(1),MP4);check(true,"valid image and video bytes");
        reject(()->validateBytes(p.assets().getFirst(),new byte[]{0,0,0,0}),"modified file checksum");
        reject(()->validateBytes(p.assets().get(1),new byte[]{1}),"modified file size");
        reject(()->parse("http://drive.google.com/file/d/"+IMG),"HTTPS only");
        reject(()->parse("https://drive.google.com.evil.test/file/d/"+IMG),"host allowlist");
        reject(()->parse("https://drive.google.com@evil.test/file/d/"+IMG),"userinfo attack");
        reject(()->parse("https://drive.google.com/open?id="+IMG+"&id="+VID),"ambiguous query");
        reject(()->f.plan("https://drive.google.com/file/d/"+VID+"/view",null),"root authorization");
        reject(()->DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),f,new Limits(1,100,10,100,100,100)),"file count cap");
        reject(()->DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),f,new Limits(100,100,0,100,100,100)),"folder depth cap");
        reject(()->DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),f,new Limits(100,100,10,3,100,100)),"image size cap");
        reject(()->DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),f,new Limits(100,100,10,100,100,5)),"aggregate byte cap");
        reject(()->f.plan("",null),"empty row");
        var changed=media(IMG,"a.jpg","image/jpeg",JPG,"3");f.kids.put(ROOT,List.of(changed,f.files.get(SUB),f.files.get(DOC)));
        check(!p.fingerprint().equals(f.plan(ROOT_URL+"\n"+IMG_URL,DIRECT).fingerprint()),"revision change invalidates preview");
        check(!assetKey(ws,p.assets().getFirst()).equals(assetKey(ws,f.plan(ROOT_URL,null).assets().getFirst())),"revision changes asset ID");
        f.kids.put(ROOT,List.of(new FileInfo(SHORT,null,"shortcut","application/vnd.google-apps.shortcut",-1,"1",null,false,false,null)));
        reject(()->f.plan(ROOT_URL,null),"shortcut fail closed");
        f.kids.put(ROOT,List.of(media(IMG,"unsupported.gif","image/gif",JPG,"1")));
        reject(()->f.plan(ROOT_URL,null),"unsupported image not silently lost");
        f.kids.put(ROOT,List.of(new FileInfo(IMG,null,"a.jpg","image/jpeg",4,"1",md5(JPG),false,false,null)));
        reject(()->f.plan(ROOT_URL,null),"no download permission");
        Fake large=new Fake();
        List<FileInfo> many=new ArrayList<>();
        for(int i=0;i<1558;i++) many.add(media("image_large_"+i,String.format("a%04d.jpg",i),"image/jpeg",JPG,"1"));
        for(int i=0;i<7;i++) many.add(media("video_large_"+i,String.format("v%04d.mp4",i),"video/mp4",MP4,"1"));
        many.add(new FileInfo("sidecar_123456",null,"clip.mp4 44100.pek","application/octet-stream",100,"1",null,true,false,null));
        large.kids.put(ROOT,many);
        Limits big=new Limits(5000,5000,10,10*1024*1024,50*1024*1024,2048L*1024*1024);
        Plan lp=DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),large,big);
        check(lp.assets().size()==1565&&lp.ignored().size()==1,"large folder: 1558 images + 7 videos + reported peak sidecar");
        Set<String> processed=new HashSet<>(); int cursor=0, batches=0, videos=0;
        while(cursor<lp.assets().size()) {
            int end=batchEnd(lp,cursor,5,30L*1024*1024);
            if(end<=cursor||end-cursor>5) throw new AssertionError("batch size");
            for(Asset a:lp.assets().subList(cursor,end)) {
                if(!processed.add(a.driveId()))throw new AssertionError("duplicate");
                if(a.type().equals("VIDEO")){if(end-cursor!=1)throw new AssertionError("video not isolated");videos++;}
            }
            cursor=end;batches++;
        }
        check(processed.size()==1565&&videos==7&&batches==319,"all 1565 assets visited exactly once in bounded batches");
        reject(()->batchEnd(lp,1565,5,30L*1024*1024),"invalid cursor rejected");
        reject(()->batchEnd(lp,-1,5,30L*1024*1024),"negative cursor rejected");
        check(batchEnd(lp,0,5,5)==1,"batch byte budget");
        Collections.reverse(many);
        check(lp.fingerprint().equals(DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),large,big).fingerprint()),"large plan stable ordering");
        many.add(new FileInfo("unknown_123456",null,"unknown.bin","application/octet-stream",100,"1",null,true,false,null));
        reject(()->DriveMediaPlan.plan(ROOT_URL,null,Set.of(ROOT),large,big),"unknown binary remains blocked");
        System.out.println("DRIVE MEDIA PLAN PASS: "+passed+" checks");
    }
}
