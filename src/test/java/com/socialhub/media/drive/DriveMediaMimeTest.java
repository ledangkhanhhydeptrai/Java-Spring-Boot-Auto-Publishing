package com.socialhub.media.drive;
import org.junit.jupiter.api.Test;
class DriveMediaMimeTest {
    @Test void unsupportedMimeRemainsSeparateFromAuthorizationAndValidMedia() {
        DriveMediaMimeSmoke.main(new String[0]);
    }
}
