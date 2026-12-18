package com.socialhub.media.drive;
import org.junit.jupiter.api.Test;
class LargeVideoStreamingTest {
    @Test void providerSizePolicy(){LargeVideoPolicySmoke.main(new String[0]);}
    @Test void boundedStreaming() throws Exception {LargeVideoStreamingSmoke.main(new String[0]);}
}
