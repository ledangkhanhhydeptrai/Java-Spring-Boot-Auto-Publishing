package com.socialhub.media.service.implement;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CloudinaryNormalizedImageTest {
    private static final byte[] IMAGE = {1, 2, 3};
    private static final String JPG = "https://res.cloudinary.com/test/image/upload/v1/image.jpg";

    @Test void requestsRealConversionAndChecksReceipt() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(eq(IMAGE), anyMap())).thenAnswer(invocation -> {
            Map<?, ?> options = invocation.getArgument(1);
            assertEquals("jpg", options.get("format"));
            assertEquals("image", options.get("resource_type"));
            assertEquals(false, options.get("overwrite"));
            assertEquals("drive-key", options.get("public_id"));
            return Map.of("format", "jpg", "secure_url", JPG);
        });
        assertEquals(JPG, new CloudinaryStorageService(cloudinary).uploadNormalizedImage(IMAGE, "drive-key"));
    }

    @Test void rejectsUnconvertedReceiptAndKeepsProviderFailureDistinct() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(eq(IMAGE), anyMap()))
                .thenReturn(Map.of("format", "heic", "secure_url", JPG))
                .thenReturn(Map.of("format", "jpg", "secure_url", "https://example.com/image.jpg"))
                .thenThrow(new IOException("private provider details"));
        var storage = new CloudinaryStorageService(cloudinary);
        for(int i=0; i<3; i++) {
            var ex = assertThrows(IllegalStateException.class, () -> storage.uploadNormalizedImage(IMAGE, "drive-key"));
            assertEquals("Cloudinary JPEG conversion failed", ex.getMessage());
            assertNull(ex.getCause());
        }
    }
}
