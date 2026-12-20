package com.socialhub.media.service.implement;

import org.junit.jupiter.api.Test;

class ThreadsVideoNormalizationTest {
    @Test void validatesDeliveryAndActualSdkSerialization() { ThreadsVideoProfileSmoke.main(new String[0]); }
    @Test void checksPendingAndIdempotentReady() { ThreadsVideoNormalizerSmoke.main(new String[0]); }
}
