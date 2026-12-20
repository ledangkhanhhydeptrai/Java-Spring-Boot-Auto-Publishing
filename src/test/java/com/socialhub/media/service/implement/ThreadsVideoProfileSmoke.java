package com.socialhub.media.service.implement;

import com.cloudinary.Cloudinary;
import com.cloudinary.EagerTransformation;
import com.cloudinary.utils.ObjectUtils;
import java.util.List;

/** Standalone smoke using the actual Cloudinary SDK, no credentials, no network. */
public final class ThreadsVideoProfileSmoke {
    private static final String KEY="drive_v2_"+"a".repeat(64);
    private static final String RAW="https://res.cloudinary.com/test/video/upload/v123/socialhub/videos/"+KEY+".mp4";
    private static void check(boolean ok,String code) { if(!ok) throw new AssertionError(code); }
    private static void rejects(String url) {
        try { ThreadsVideoProfile.delivery("test",KEY,url); }
        catch(IllegalArgumentException expected) { return; }
        throw new AssertionError("Unsafe delivery accepted");
    }
    public static void main(String[] args) {
        var result=ThreadsVideoProfile.delivery("test",KEY,RAW);
        check(!result.alreadyNormalized(),"RAW");
        check(result.url().equals(RAW.replace("/video/upload/","/video/upload/"+ThreadsVideoProfile.TRANSFORMATION+"/")),"URL");
        check(ThreadsVideoProfile.delivery("test",KEY,result.url()).alreadyNormalized(),"READY");
        check(ThreadsVideoProfile.delivery("test",KEY,RAW.replace(".mp4",".mov")).url().equals(result.url()),"MOV_TO_MP4");
        check(ThreadsVideoProfile.variantKey(KEY).matches("drive_v2_[a-f0-9]{64}"),"KEY_FORMAT");
        check(!KEY.equals(ThreadsVideoProfile.variantKey(KEY)),"SEPARATE_KEY");
        check(!ThreadsVideoProfile.variantKey(KEY).equals(ThreadsVideoProfile.variantKey("drive_v2_"+"b".repeat(64))),"REVISION_ISOLATION");
        rejects(RAW.replace("res.cloudinary.com","evil.example"));
        rejects(RAW.replace("/test/","/foreign/"));
        rejects(RAW+"?x=1");
        rejects(RAW.replace(KEY,"drive_v2_"+"b".repeat(64)));
        rejects(RAW.replace("https://","http://"));
        byte[] header=new byte[1024];header[4]='f';header[5]='t';header[6]='y';header[7]='p';
        String type="video/mp4;codecs=avc1";
        check(ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/91970054","1024",header),"H264_READY");
        check(ThreadsVideoProfile.completeRange(206,"video/mp4; codecs=\"avc1.64001f,mp4a.40.2\"","bytes 0-1023/77908748","1024",header),"CODEC_LIST");
        check(!ThreadsVideoProfile.completeRange(200,type,null,null,header),"STREAMING_NOT_READY");
        check(!ThreadsVideoProfile.completeRange(206,"video/mp4;codecs=hvc1","bytes 0-1023/91970054","1024",header),"HEVC_REJECTED");
        check(!ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/*","1024",header),"UNKNOWN_LENGTH");
        check(!ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/1000000001","1024",header),"OVERSIZE");
        check(!ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/999","1024",header),"TRUNCATED");
        check(!ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/91970054","1024",new byte[1024]),"INVALID_MP4");
        check(!ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/91970054","0",header),"ZERO_LENGTH");
        check(!ThreadsVideoProfile.completeRange(206,type,"bytes 0-1023/91970054","1024",new byte[512]),"SHORT_BODY");
        var cloudinary=new Cloudinary(ObjectUtils.asMap("cloud_name","test","api_key","test","api_secret","test"));
        var eager=new EagerTransformation();
        eager.rawTransformation(ThreadsVideoProfile.TRANSFORMATION);eager.format("mp4");
        var params=cloudinary.uploader().buildUploadParams(ObjectUtils.asMap(
                "resource_type","video","type","upload","eager",List.of(eager),"eager_async",true));
        check((ThreadsVideoProfile.TRANSFORMATION+"/mp4").equals(params.get("eager")),"SDK_EAGER_SERIALIZATION: "+params.get("eager"));
        System.out.println("THREADS VIDEO PROFILE + CLOUDINARY SDK SERIALIZATION PASS");
    }
}
