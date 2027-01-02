package com.socialhub.googlesheets.company;

/** Fixed diagnostic codes only; never includes Sheet content, links, tokens or provider bodies. */
final class CompanySheetDiagnostics {
    private CompanySheetDiagnostics() {}

    static String dispatchFailure(com.socialhub.common.ApiException e) {
        if(e.status==org.springframework.http.HttpStatus.FORBIDDEN || e.status==org.springframework.http.HttpStatus.UNAUTHORIZED)
            return "AUTH_REQUIRED";
        if(e instanceof com.socialhub.media.drive.DriveMediaCenterService.MediaAdmissionBusy)
            return "WAIT_MEDIA_BUSY";
        String message=e.getMessage();
        if(message!=null && message.matches("[A-Z_]{1,45}")) return message;
        // Unknown 429 is not proof of Sheets quota or local contention.
        return e.status==org.springframework.http.HttpStatus.TOO_MANY_REQUESTS?"CHECK_HTTP_429":"CHECK_REQUIRED";
    }

    static String headerCode(String message) {
        if (message == null) return null;
        // CompanySheetRows.validateHeader emits a fixed prefix and the expected header.
        String prefix = "Sai header cột ";
        if (!message.startsWith(prefix) || message.length() <= prefix.length()) return null;
        int at = prefix.length();
        char column = message.charAt(at);
        if (column < 'A' || column > 'Y' || column == 'N'
                || !message.substring(at + 1).startsWith("; cần ")) return null;
        return "HEADER_MISMATCH_" + column;
    }

    static String scanFailure(String stage, int http, String message) {
        if ("PREVIEW".equals(stage) || "CONFIRM_DRAFT".equals(stage)) {
            if (http == 400) {
                String header = headerCode(message);
                if (header != null) return header;
                if ("PREVIEW".equals(stage)) return "PREVIEW_BAD_REQUEST";
            }
        }
        return "RETRY_SCAN";
    }

    static String dispatchWait(String discoveryState, int errors, boolean scanLimit) {
        if ("AUTH_REQUIRED".equals(discoveryState)) return "AUTH_REQUIRED";
        if(CompanySheetDiscoveryRules.READ_QUOTA.equals(discoveryState)||CompanySheetDiscoveryRules.ORDER_QUOTA.equals(discoveryState))
            return discoveryState;
        if(CompanySheetDiscoveryRules.orderedHead(discoveryState)) return discoveryState;
        if (errors > 0) {
            if (discoveryState != null && discoveryState.matches("HEADER_MISMATCH_[A-MO-Y]"))
                return "WAIT_" + discoveryState;
            if ("PREVIEW_BAD_REQUEST".equals(discoveryState)) return "WAIT_PREVIEW_BAD_REQUEST";
            return "WAIT_DISCOVERY_ERROR";
        }
        if ("WAIT_MEDIA_BUSY".equals(discoveryState)) return discoveryState;
        if (scanLimit) return "WAIT_SCAN_LIMIT";
        return "WAIT_SCAN";
    }
}
