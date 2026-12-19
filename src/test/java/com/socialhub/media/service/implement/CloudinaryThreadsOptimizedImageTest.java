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
    @Test void validatesTransformedReceipt() throws Exception {
        Cloudinary cloudinary = mock(Cloudinary.class);
        Uploader uploader = mock(Uploader.class);
        when(cloudinary.uploader()).thenReturn(uploader);
        byte[] input = {1,2,3};
        when(uploader.upload(eq(input), anyMap())).thenAnswer(call -> {
            Map<?,?> options = call.getArgument(1);
            assertEquals(false, options.get("overwrite"));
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
}
