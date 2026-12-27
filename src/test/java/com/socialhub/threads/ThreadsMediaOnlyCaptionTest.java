package com.socialhub.threads;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ThreadsMediaOnlyCaptionTest {
    @Test void mediaOnlyOmitsTextParameterWithoutChangingLegacyOrNormalCaptions() {
        assertEquals("",ThreadsPublishingService.mediaCaptionForm("",true));
        assertEquals("",ThreadsPublishingService.mediaCaptionForm("   ",true));
        assertEquals("&text=",ThreadsPublishingService.mediaCaptionForm("",false));
        assertEquals("&text=Hello+world",ThreadsPublishingService.mediaCaptionForm("Hello world",true));
        assertEquals("&text=Hello+world",ThreadsPublishingService.mediaCaptionForm("Hello world",false));
    }
}
