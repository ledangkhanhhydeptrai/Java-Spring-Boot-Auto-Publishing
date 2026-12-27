package com.socialhub.media.service.implement;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Only fixed labels and verified HTTP status codes may leave the provider error boundary. */
record CloudinaryThreadsImageDiagnostic(Integer httpStatus, Reason reason) {
    enum Reason {
        FILE_TOO_LARGE, AUTHORIZATION, RATE_LIMIT, QUOTA_OR_LIMIT,
        TRANSFORMATION, INVALID_IMAGE, PROVIDER_UNAVAILABLE, NETWORK_IO,
        REQUEST_REJECTED, UNKNOWN
    }

    private static final Pattern SDK_STATUS =
            Pattern.compile("^Server returned unexpected status code - ([45][0-9]{2})(?:\\D|$)");

    static CloudinaryThreadsImageDiagnostic fromError(Object error) {
        if (!(error instanceof Map<?, ?> fields)) return classify(null, null, false);
        Object code = fields.get("http_code");
        Integer status = code instanceof Number n && n.intValue() >= 400 && n.intValue() <= 599
                && n.doubleValue() == n.intValue() ? n.intValue() : null;
        Object message = fields.get("message");
        return classify(status, message instanceof String s ? s : null, false);
    }

    static CloudinaryThreadsImageDiagnostic fromException(Exception ex) {
        String message = ex.getMessage();
        Integer status = null;
        if (message != null) {
            var matcher = SDK_STATUS.matcher(message);
            if (matcher.find()) status = Integer.valueOf(matcher.group(1));
        }
        return classify(status, message, ex instanceof IOException);
    }

    private static CloudinaryThreadsImageDiagnostic classify(Integer status, String message, boolean io) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        Reason reason;
        if (Integer.valueOf(413).equals(status) || m.contains("file size too large")
                || m.contains("file too large") || m.contains("maximum file size")
                || m.contains("file size limit") || m.contains("payload too large")) {
            reason = Reason.FILE_TOO_LARGE;
        } else if (Integer.valueOf(401).equals(status) || Integer.valueOf(403).equals(status)
                || m.contains("invalid signature") || m.contains("invalid api key")
                || m.contains("unauthorized")) {
            reason = Reason.AUTHORIZATION;
        } else if (Integer.valueOf(429).equals(status) || m.contains("rate limit")
                || m.contains("too many requests")) {
            reason = Reason.RATE_LIMIT;
        } else if (m.contains("quota") || m.contains("credit limit") || m.contains("usage limit")) {
            reason = Reason.QUOTA_OR_LIMIT;
        } else if (m.contains("transformation")) {
            reason = Reason.TRANSFORMATION;
        } else if (m.contains("invalid image") || m.contains("unsupported image")
                || m.contains("unsupported format") || m.contains("invalid image file")) {
            reason = Reason.INVALID_IMAGE;
        } else if (status != null && status >= 500) {
            reason = Reason.PROVIDER_UNAVAILABLE;
        } else if (io) {
            reason = Reason.NETWORK_IO;
        } else if (status != null && status >= 400) {
            reason = Reason.REQUEST_REJECTED;
        } else {
            reason = Reason.UNKNOWN;
        }
        return new CloudinaryThreadsImageDiagnostic(status, reason);
    }
}
