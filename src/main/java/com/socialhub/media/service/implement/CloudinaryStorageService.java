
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
