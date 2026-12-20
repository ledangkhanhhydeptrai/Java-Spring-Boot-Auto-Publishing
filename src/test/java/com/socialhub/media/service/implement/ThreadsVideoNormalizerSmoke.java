package com.socialhub.media.service.implement;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import com.cloudinary.http44.UploaderStrategy;
import com.cloudinary.utils.ObjectUtils;
import java.util.Map;

/** No network or live publish: prove pending, cooldown, ready and foreign-origin behavior. */
public final class ThreadsVideoNormalizerSmoke {
    private static final String KEY="drive_v2_"+"a".repeat(64);
    private static final String RAW="https://res.cloudinary.com/test/video/upload/v123/socialhub/videos/"+KEY+".mp4";
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static final class FakeCloud extends Cloudinary {
        private int requests;
        private FakeCloud(){super(ObjectUtils.asMap("cloud_name","test","api_key","test","api_secret","test"));}
        @Override public Uploader uploader() {
            return new Uploader(this,new UploaderStrategy()) {
                @Override public Map explicit(String publicId,Map options) {
                    requests++;
                    check(publicId.equals("socialhub/videos/"+KEY),"WRONG_PUBLIC_ID");
                    check(Boolean.TRUE.equals(options.get("eager_async")),"NOT_ASYNC");
                    check((ThreadsVideoProfile.TRANSFORMATION+"/mp4").equals(buildUploadParams(options).get("eager")),"PROFILE");
                    return Map.of("status","processing");
                }
            };
        }
    }
    private static final class FakeNormalizer extends ThreadsVideoNormalizer {
        boolean ready;
        FakeNormalizer(Cloudinary cloud){super(cloud);}
        @Override boolean probe(String url){return ready;}
    }
    private static void pending(FakeNormalizer n){
        try{n.ready(KEY,RAW);throw new AssertionError("PENDING_RETURNED_URL");}
        catch(ThreadsVideoNormalizer.Pending expected){check(expected.getMessage().equals("WAIT_VIDEO_NORMALIZATION"),"STATE");}
    }
    public static void main(String[] args){
        FakeCloud cloud=new FakeCloud();FakeNormalizer normalizer=new FakeNormalizer(cloud);
        pending(normalizer);pending(normalizer);
        check(cloud.requests==1,"DUPLICATE_EAGER_REQUEST");
        normalizer.ready=true;
        String url=normalizer.ready(KEY,RAW);
        check(normalizer.matchesVariant(KEY,url),"READY_VARIANT");
        check(!normalizer.matchesVariant("drive_v2_"+"b".repeat(64),url),"WRONG_REVISION");
        check(url.equals(normalizer.ready(KEY,url)),"SECOND_TRANSFORMATION");
        check(cloud.requests==1,"UNNECESSARY_REQUEST");
        try{normalizer.ready(KEY,RAW.replace("/test/","/other/"));throw new AssertionError("FOREIGN_CLOUD");}
        catch(com.socialhub.common.ApiException expected){check(expected.getMessage().equals("VIDEO_MAPPING_INVALID"),"FOREIGN_STATE");}
        System.out.println("THREADS VIDEO NORMALIZER PENDING + IDEMPOTENT READY PASS");
    }
}
