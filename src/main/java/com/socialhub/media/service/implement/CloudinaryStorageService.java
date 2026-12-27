
package com.socialhub.media.service.implement;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class CloudinaryStorageService {

    private final Cloudinary cloudinary;

    public String uploadImage(
            byte[] imageBytes,
            String publicId
    ) {
        log.info(
                "[CLOUDINARY] Starting upload | publicId={} | size={} bytes",
                publicId,
                imageBytes == null ? 0 : imageBytes.length
        );

        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException(
                    "Image cannot be empty"
            );
        }

        try {
            log.info("[CLOUDINARY] Calling Cloudinary API");

            Map<?, ?> result = cloudinary.uploader().upload(
                    imageBytes,
                    ObjectUtils.asMap(
                            "resource_type", "image",
                            "folder", "socialhub/posts",
                            "public_id", publicId,
                            "overwrite", false,
                            "unique_filename", false
                    )
            );

            log.info(
                    "[CLOUDINARY] Upload response received | publicId={}",
                    publicId
            );

            Object secureUrl = result.get("secure_url");

            if (!(secureUrl instanceof String url)
                    || url.isBlank()) {
                throw new IllegalStateException(
                        "Cloudinary did not return secure_url"
                );
            }

            log.info(
                    "[CLOUDINARY] Upload successful | publicId={}",
                    publicId
            );

            return url;

        } catch (IOException | RuntimeException e) {

            log.error(
                    "[CLOUDINARY] Upload FAILED | publicId={} | type={} | message={}",
                    publicId,
                    e.getClass().getName(),
                    e.getMessage(),
                    e
            );

            throw new IllegalStateException(
                    "Cloudinary image upload failed",
                    e
            );
        }
    }

    /** Convert new still-image formats at upload; require an actual JPEG receipt. */
    public String uploadNormalizedImage(byte[] imageBytes, String publicId) {
        if (imageBytes == null || imageBytes.length == 0) throw new IllegalArgumentException("Image cannot be empty");
        try {
            Map<?, ?> result = cloudinary.uploader().upload(imageBytes, ObjectUtils.asMap(
                    "resource_type", "image", "folder", "socialhub/posts",
                    "public_id", publicId, "overwrite", false, "unique_filename", false,
                    "format", "jpg"));
            Object format = result.get("format");
            Object secureUrl = result.get("secure_url");
            if (!("jpg".equals(format) || "jpeg".equals(format))
                    || !(secureUrl instanceof String url) || !CloudinaryImageUrl.isJpegDeliveryUrl(url)) {
                throw new IllegalStateException("Cloudinary did not confirm JPEG conversion");
            }
            return url;
        } catch (IOException | RuntimeException e) {
            // Never expose provider URLs, authentication parameters or raw error messages.
            log.warn("[CLOUDINARY] JPEG conversion failed | type={}", e.getClass().getSimpleName());
            throw new IllegalStateException("Cloudinary JPEG conversion failed");
        }
    }

    /** Incoming transformation: store a separate bounded JPEG, never overwrite the Drive original. */
    public String uploadThreadsOptimizedImage(byte[] imageBytes, String publicId) {
        return uploadThreadsImage(imageBytes,publicId,false);
    }

    public String uploadThreadsPreparedImage(byte[] imageBytes, String publicId) {
        return uploadThreadsImage(imageBytes,publicId,true);
    }

    private String uploadThreadsImage(byte[] imageBytes, String publicId, boolean prepared) {
        if (imageBytes == null || imageBytes.length == 0 || imageBytes.length > (prepared ? 7_500_000L : 30L * 1024 * 1024))
            throw new IllegalArgumentException("Invalid Threads image input");
        // Request structured SDK errors locally; retain exactly the same upload parameters and receipt checks.
        Map<?, ?> result;
        try {
            var options = ObjectUtils.asMap(
                    "resource_type", "image", "folder", "socialhub/posts",
                    "public_id", publicId, "overwrite", false, "unique_filename", false,
                    "format", "jpg", "return_error", true);
            if (!prepared) options.put("transformation", "a_auto/c_limit,w_2048,h_2048/b_white,q_80");
            result = cloudinary.uploader().upload(imageBytes, options);
        } catch (IOException | RuntimeException ex) {
            var diagnostic = CloudinaryThreadsImageDiagnostic.fromException(ex);
            log.warn("[CLOUDINARY] Threads image optimization failed inputBytes={} providerHttp={} reason={} type={}",
                    imageBytes.length, diagnostic.httpStatus(), diagnostic.reason(), ex.getClass().getSimpleName());
            throw new IllegalStateException("Cloudinary Threads image optimization failed");
        }
        if (result != null && result.containsKey("error")) {
            var diagnostic = CloudinaryThreadsImageDiagnostic.fromError(result.get("error"));
            log.warn("[CLOUDINARY] Threads image optimization failed inputBytes={} providerHttp={} reason={}",
                    imageBytes.length, diagnostic.httpStatus(), diagnostic.reason());
            throw new IllegalStateException("Cloudinary Threads image optimization failed");
        }
        Object secureUrl = result == null ? null : result.get("secure_url");
        if (!(secureUrl instanceof String url) || !CloudinaryImageUrl.isJpegDeliveryUrl(url)
                || !"image".equals(result.get("resource_type"))
                || !"jpg".equals(result.get("format"))
                || !(result.get("bytes") instanceof Number bytes)
                || bytes.longValue() <= 0 || bytes.longValue() > 8_000_000L
                || !(result.get("width") instanceof Number width) || width.longValue() <= 0 || width.longValue() > 2048
                || !(result.get("height") instanceof Number height) || height.longValue() <= 0 || height.longValue() > 2048) {
            log.warn("[CLOUDINARY] Threads image optimization failed inputBytes={} reason=UNVERIFIED_RECEIPT",
                    imageBytes.length);
            throw new IllegalStateException("Cloudinary Threads image optimization failed");
        }
        log.info("[CLOUDINARY] Threads optimized image verified inputBytes={} outputBytes={}", imageBytes.length, bytes.longValue());
        return url;
    }

    public String uploadVideo(
            byte[] videoBytes,
            String publicId
    ) {

        if (videoBytes == null || videoBytes.length == 0) {
            throw new IllegalArgumentException(
                    "Video cannot be empty"
            );
        }

        try {
            log.info(
                    "[CLOUDINARY VIDEO] Starting upload | publicId={} | size={}",
                    publicId,
                    videoBytes.length
            );

            Map<?, ?> result = cloudinary.uploader().upload(
                    videoBytes,
                    ObjectUtils.asMap(
                            "resource_type", "video",
                            "folder", "socialhub/videos",
                            "public_id", publicId,
                            "overwrite", false,
                            "unique_filename", false
                    )
            );

            Object secureUrl = result.get("secure_url");

            if (!(secureUrl instanceof String url)
                    || url.isBlank()) {
                throw new IllegalStateException(
                        "Cloudinary video upload returned no secure_url"
                );
            }

            log.info(
                    "[CLOUDINARY VIDEO] Upload successful | publicId={}",
                    publicId
            );

            return url;

        } catch (IOException | RuntimeException e) {

            log.error(
                    "[CLOUDINARY VIDEO] Upload failed | publicId={}",
                    publicId,
                    e
            );

            throw new IllegalStateException(
                    "Cloudinary video upload failed",
                    e
            );
        }
    }
    /** Chunked upload using the existing signed Cloudinary configuration and stable receipt key. */
    public String uploadLargeVideo(java.nio.file.Path file,String publicId,long expectedBytes) throws IOException {
        if(expectedBytes<=0 || java.nio.file.Files.size(file)!=expectedBytes)
            throw new IllegalArgumentException("Invalid large video file");
        try {
            Map<?,?> result=cloudinary.uploader().uploadLarge(file.toFile(),ObjectUtils.asMap(
                    "resource_type","video","folder","socialhub/videos","public_id",publicId,
                    "overwrite",false,"unique_filename",false,"chunk_size",10_000_000));
            Object url=result.get("secure_url"), bytes=result.get("bytes");
            // Only a final receipt with the exact asset size is accepted. No partial chunk receipt.
            if(!(url instanceof String value)||value.isBlank()||! "video".equals(result.get("resource_type"))
                    || !(bytes instanceof Number n)||n.longValue()!=expectedBytes
                    || Boolean.FALSE.equals(result.get("done")))
                throw new IllegalStateException("Cloudinary large video final receipt not verified");
            return value;
        } catch(IOException | RuntimeException e) {
            log.warn("[CLOUDINARY VIDEO] Chunk upload failed | type={}",e.getClass().getSimpleName());
            throw new IllegalStateException("Cloudinary chunk upload failed");
        }
    }
}
