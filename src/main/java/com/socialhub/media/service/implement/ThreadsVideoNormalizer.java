package com.socialhub.media.service.implement;

import com.cloudinary.Cloudinary;
import com.cloudinary.EagerTransformation;
import com.cloudinary.utils.ObjectUtils;
import com.socialhub.common.ApiException;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.HttpURLConnection;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Prepare the immutable H.264 delivery variant; no Threads publish calls. */
@Service
public class ThreadsVideoNormalizer {
    public static final class Pending extends ApiException {
        public Pending() { super(HttpStatus.SERVICE_UNAVAILABLE, "WAIT_VIDEO_NORMALIZATION"); }
    }
    private final Cloudinary cloudinary;
    private final Semaphore slots = new Semaphore(2);
    private final Map<String,Long> requests = new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,Long> e) { return size() > 2048; }
    };
    private static final long RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);

    public ThreadsVideoNormalizer(Cloudinary cloudinary) { this.cloudinary = cloudinary; }

    public boolean localReceipt(String key,String url) {return ThreadsVideoProfile.localReceipt(cloudinary.config.cloudName,key,url);}

    public boolean normalized(String key, String url) {
        if(localReceipt(key,url)) return true;
        try { return ThreadsVideoProfile.delivery(cloudinary.config.cloudName,key,url).alreadyNormalized(); }
        catch (RuntimeException e) { return false; }
    }

    public boolean matchesVariant(String originalKey, String url) {
        try {
            if(localReceipt(ThreadsVideoProfile.localVariantKey(originalKey),url)) return true;
            var d = ThreadsVideoProfile.delivery(cloudinary.config.cloudName,originalKey,url);
            return d.alreadyNormalized() && d.publicId().equals("socialhub/videos/" + originalKey);
        } catch (RuntimeException e) { return false; }
    }

    public String ready(String key, String original) {
        if(localReceipt(key,original)) return original;
        final ThreadsVideoProfile.Delivery delivery;
        try { delivery = ThreadsVideoProfile.delivery(cloudinary.config.cloudName,key,original); }
        catch (RuntimeException e) { throw new ApiException(HttpStatus.CONFLICT,"VIDEO_MAPPING_INVALID"); }
        if (!slots.tryAcquire()) throw new Pending();
        try {
            if (Thread.currentThread().isInterrupted()) throw new Pending();
            if (probe(delivery.url())) {
                synchronized (requests) { requests.remove(delivery.publicId()); }
                return delivery.url();
            }
            // No sleep or polling loop on a discovery/dispatch worker. Retry on next scheduled cycle.
            synchronized (requests) {
                long now = System.nanoTime();
                Long last = requests.get(delivery.publicId());
                if (last != null && now - last < RETRY_NANOS) throw new Pending();
                requests.put(delivery.publicId(),now);
            }
            try {
                EagerTransformation eager = new EagerTransformation();
                eager.rawTransformation(ThreadsVideoProfile.TRANSFORMATION);
                eager.format("mp4");
                cloudinary.uploader().explicit(delivery.publicId(), ObjectUtils.asMap(
                        "resource_type","video","type","upload","eager",List.of(eager),"eager_async",true,
                        "connect_timeout",5000,"connection_request_timeout",5000,"timeout",15000));
                LoggerFactory.getLogger(getClass()).info("Company Threads H264 preparation requested");
            } catch (Exception e) {
                LoggerFactory.getLogger(getClass()).warn("Company Threads H264 preparation deferred type={}",e.getClass().getSimpleName());
            }
            throw new Pending();
        } finally { slots.release(); }
    }

    // Package visibility for a mocked transport in tests. Never follow redirects or download an entire video.
    boolean probe(String url) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(url).toURL().openConnection(java.net.Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("Range","bytes=0-1023");
            connection.setRequestProperty("Accept-Encoding","identity");
            int status = connection.getResponseCode();
            if (status != 206 || !"1024".equals(connection.getHeaderField("Content-Length"))) return false;
            try (var in = connection.getInputStream()) {
                return ThreadsVideoProfile.completeRange(status,connection.getContentType(),
                        connection.getHeaderField("Content-Range"),connection.getHeaderField("Content-Length"),in.readNBytes(1024));
            }
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
