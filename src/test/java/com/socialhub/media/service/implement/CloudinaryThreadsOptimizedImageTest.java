package com.socialhub.media.service.implement;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CloudinaryThreadsOptimizedImageTest {
    private static final String URL = "https://res.cloudinary.com/test/image/upload/v1/image.jpg";
    @Test void preparedImageDoesNotRequestSecondTransformation() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        byte[] input = {1,2,3};
        when(uploader.upload(eq(input), anyMap())).thenAnswer(call -> {
            Map<?,?> options = call.getArgument(1);
            assertFalse(options.containsKey("transformation"));
            assertEquals(false, options.get("overwrite"));
            return Map.of("secure_url",URL,"resource_type","image","format","jpg","bytes",1000,"width",2048,"height",1024);
        });
        assertEquals(URL,new CloudinaryStorageService(cloudinary).uploadThreadsPreparedImage(input,"key"));
    }
    @Test void validatesTransformedReceipt() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        byte[] input = {1,2,3};
        when(uploader.upload(eq(input), anyMap())).thenAnswer(call -> {
            Map<?,?> options = call.getArgument(1);
            assertEquals(false, options.get("overwrite"));
            assertEquals(true, options.get("return_error"));
            assertEquals("jpg", options.get("format"));
            assertEquals("a_auto/c_limit,w_2048,h_2048/b_white,q_80", options.get("transformation"));
            return Map.of("secure_url",URL,"resource_type","image","format","jpg","bytes",7500000,"width",2048,"height",1024);
        });
        assertEquals(URL,new CloudinaryStorageService(cloudinary).uploadThreadsOptimizedImage(input,"key"));
    }
    @Test void rejectsOversizedOrIncompleteReceipt() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(any(byte[].class), anyMap())).thenReturn(
            Map.of("secure_url",URL,"resource_type","image","format","jpg","bytes",8000001,"width",2048,"height",1024),
            Map.of("secure_url",URL,"format","jpg"));
        var service = new CloudinaryStorageService(cloudinary);
        assertThrows(IllegalStateException.class, () -> service.uploadThreadsOptimizedImage(new byte[]{1},"key"));
        assertThrows(IllegalStateException.class, () -> service.uploadThreadsOptimizedImage(new byte[]{1},"key"));
    }
    @Test void rejectsStructuredProviderErrorWithoutExposingRawMessage() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(any(byte[].class), anyMap())).thenReturn(
                Map.of("error", Map.of("http_code", 400,
                        "message", "File size too large. private-token-example"),
                        "secure_url", URL, "resource_type", "image", "format", "jpg",
                        "bytes", 1000, "width", 100, "height", 100));
        var service = new CloudinaryStorageService(cloudinary);
        var ex = assertThrows(IllegalStateException.class,
                () -> service.uploadThreadsOptimizedImage(new byte[]{1}, "key"));
        assertEquals("Cloudinary Threads image optimization failed", ex.getMessage());
        assertNull(ex.getCause());
        verify(uploader, times(1)).upload(any(byte[].class), anyMap());
    }
    @Test void classifiesProviderErrorsWithoutReturningRawMessages() {
        var d = CloudinaryThreadsImageDiagnostic.fromError(Map.of("http_code", 400,
                "message", "File size too large. private-token-example"));
        assertEquals(400, d.httpStatus());
        assertEquals(CloudinaryThreadsImageDiagnostic.Reason.FILE_TOO_LARGE, d.reason());
        assertFalse(d.toString().contains("private-token-example"));
        var rate = CloudinaryThreadsImageDiagnostic.fromError(Map.of("http_code", 429));
        assertEquals(CloudinaryThreadsImageDiagnostic.Reason.RATE_LIMIT, rate.reason());
        var unavailable = CloudinaryThreadsImageDiagnostic.fromException(
                new RuntimeException("Server returned unexpected status code - 503 - private-token-example"));
        assertEquals(503, unavailable.httpStatus());
        assertEquals(CloudinaryThreadsImageDiagnostic.Reason.PROVIDER_UNAVAILABLE, unavailable.reason());
        assertFalse(unavailable.toString().contains("private-token-example"));
        var unknown = CloudinaryThreadsImageDiagnostic.fromError("private-token-example");
        assertNull(unknown.httpStatus());
        assertEquals(CloudinaryThreadsImageDiagnostic.Reason.UNKNOWN, unknown.reason());
    }
    @Test void rejectsNullProviderResponse() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.upload(any(byte[].class), anyMap())).thenReturn(null);
        assertThrows(IllegalStateException.class, () ->
                new CloudinaryStorageService(cloudinary).uploadThreadsOptimizedImage(new byte[]{1}, "key"));
    }
}
