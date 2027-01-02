package com.socialhub.googlesheets.company;
import com.socialhub.common.ApiException;
import com.socialhub.media.drive.DriveMediaCenterService;
import org.springframework.http.HttpStatus;
import org.junit.jupiter.api.Test;
class CompanySheetMediaAdmissionTest {
    private static void eq(String expected,String actual){if(!expected.equals(actual))throw new AssertionError(actual);}
    public static void main(String[] args){
        eq("WAIT_MEDIA_BUSY",CompanySheetDiagnostics.dispatchFailure(new DriveMediaCenterService.MediaAdmissionBusy("busy")));
        eq("CHECK_HTTP_429",CompanySheetDiagnostics.dispatchFailure(new ApiException(HttpStatus.TOO_MANY_REQUESTS,"unclassified provider")));
        eq("AUTH_REQUIRED",CompanySheetDiagnostics.dispatchFailure(new ApiException(HttpStatus.FORBIDDEN,"WAIT_MEDIA_BUSY")));
        eq("SOURCE_CHANGED",CompanySheetDiagnostics.dispatchFailure(new ApiException(HttpStatus.CONFLICT,"SOURCE_CHANGED")));
        eq("CHECK_REQUIRED",CompanySheetDiagnostics.dispatchFailure(new ApiException(HttpStatus.BAD_REQUEST,"sensitive text")));
        eq("WAIT_MEDIA_BUSY",CompanySheetDiagnostics.dispatchWait("WAIT_MEDIA_BUSY",0,false));
        System.out.println("MEDIA ADMISSION DIAGNOSTICS PASS");
    }
    @Test void classify(){main(new String[0]);}
}
