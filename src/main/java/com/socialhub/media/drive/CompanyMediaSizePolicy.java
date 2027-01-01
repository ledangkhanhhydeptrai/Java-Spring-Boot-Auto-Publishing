package com.socialhub.media.drive;

/** Provider file-size limits are separate from the transport budget.
 * Applies to original Drive bytes conservatively; never promises provider acceptance.
 * Threads: https://developers.facebook.com/documentation/threads/posts#media-specifications
 * Facebook: version-specific Page Photos reference. Unknown versions retain a conservative ceiling.
 */
public final class CompanyMediaSizePolicy {
    static final long MIB = 1024L * 1024L;
    static final long TRANSPORT_VIDEO_MAX = 95 * MIB; // existing small byte-array route
    static final long TRANSPORT_IMAGE_MAX = 10 * MIB; // DriveMediaPlan.Limits
    static final long THREADS_VIDEO_MAX = 1_000_000_000L;
    static final long LEGACY_LOCAL_INPUT_MAX = 2048 * MIB;
    // Absolute transport safety ceiling, not Meta delivery policy.
    static final long THREADS_LOCAL_INPUT_MAX = 8192 * MIB;
    static final long MAX_PLAN_BYTES = 8192 * MIB;
    static final long THREADS_IMAGE_MAX = 8_000_000L;
    static final long THREADS_IMAGE_INPUT_MAX = 50 * MIB;
    private CompanyMediaSizePolicy() {}

    static DriveMediaPlan.Limits localThreads(int inputMiB, DriveMediaPlan.Limits legacy) {
        return localThreads(inputMiB,legacy,false);
    }

    static DriveMediaPlan.Limits localThreads(int inputMiB, DriveMediaPlan.Limits legacy, boolean privateStorage) {
        if(inputMiB<1 || inputMiB>(privateStorage?8192:2048)) throw new IllegalArgumentException("Invalid local video input budget");
        var base=resolve("THREADS",null,954,legacy);
        long input=inputMiB*MIB;
        return new DriveMediaPlan.Limits(base.maxFiles(),base.maxEntries(),base.maxDepth(),base.maxImage(),input,
                Math.min(Math.max(4096*MIB,input),Math.multiplyExact((long)base.maxFiles(),Math.max(input,base.maxImage()))));
    }

    static DriveMediaPlan.Limits resolve(String platform, String graphVersion, int transferVideoMb,
                                         DriveMediaPlan.Limits legacy) {
        if (!"THREADS".equals(platform) && !"FACEBOOK_PAGE".equals(platform)) return legacy;
        if (transferVideoMb < 1 || transferVideoMb > 954)
            throw new IllegalArgumentException("Invalid company video transport limit");
        long providerImage = "THREADS".equals(platform) ? THREADS_IMAGE_MAX
                : "v23.0".equals(graphVersion) ? 10_000_000L : 4_000_000L;
        long videoTransfer = Math.min("THREADS".equals(platform) ? THREADS_VIDEO_MAX : TRANSPORT_VIDEO_MAX, transferVideoMb * MIB);
        long video = "THREADS".equals(platform) ? Math.min(videoTransfer, THREADS_VIDEO_MAX) : videoTransfer;
        long image = "THREADS".equals(platform) ? THREADS_IMAGE_INPUT_MAX
                : Math.min(Math.min(legacy.maxImage(), TRANSPORT_IMAGE_MAX), providerImage);
        // One bounded source plan, not a Sheet-wide limit. Actual upload is sequential.
        int fileLimit = Math.min(legacy.maxFiles(), 20);
        return new DriveMediaPlan.Limits(fileLimit, legacy.maxEntries(), legacy.maxDepth(),
                image, video, Math.min(4096L*MIB, Math.multiplyExact((long) fileLimit, Math.max(image,video))));
    }
}
