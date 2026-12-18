package com.socialhub.media.drive;

/** Safe, fixed diagnostic codes; never include URLs, tokens or provider bodies. */
public enum DriveMediaRetryReason {
    REVISION_CHANGED, SIZE_CHANGED, CHECKSUM_CHANGED,
    READ_HTTP_429, READ_HTTP_5XX, READ_TIMEOUT, READ_IO
}
