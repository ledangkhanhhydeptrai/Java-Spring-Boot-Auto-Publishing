package com.socialhub.threads;

import java.util.regex.Pattern;

/** Bound delivery of versioned, server-generated Drive images without changing their identity. */
final class CompanyThreadsImageDelivery {
    private CompanyThreadsImageDelivery() {}

    private static final Pattern DRIVE_IMAGE = Pattern.compile(
            "(https://res\\.cloudinary\\.com/[A-Za-z0-9_-]+/image/upload/)(v[0-9]+/socialhub/posts/drive_v2_[a-f0-9]{64}\\.(?:jpg|jpeg|png))");
    private static final String TRANSFORMATION = "c_limit,w_2048,h_2048,q_80,f_jpg/";

    static String boundedUrl(String original) {
        if (original == null) return null;
        var match = DRIVE_IMAGE.matcher(original);
        // Leave external, signed, already transformed and noncanonical URLs untouched.
        if (!match.matches()) return original;
        return match.group(1) + TRANSFORMATION + match.group(2);
    }
}
