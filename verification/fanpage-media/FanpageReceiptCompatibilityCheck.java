package com.socialhub.googlesheets.service;

public final class FanpageReceiptCompatibilityCheck {
    private static int count;
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        count++;
    }
    public static void main(String[] args) {
        String a="https://www.facebook.com/123_456", b="https://facebook.com/123_457";
        String h="https://www.threads.com/@account/post/abc";
        String both=a+"\n"+b;
        check(SheetPlatformStatus.facebookLink(a),"legacy single URL");
        check(SheetPlatformStatus.facebookLink(both),"multi receipt");
        check(SheetPlatformStatus.facebookLink(a+"\r\n"+b),"CRLF receipt");
        check(!SheetPlatformStatus.facebookLink(a+"\n"+a),"duplicate receipt");
        check(!SheetPlatformStatus.facebookLink(a+"\n\n"+b),"blank interior receipt");
        check(!SheetPlatformStatus.facebookLink(a+"\nhttps://evil.example/post"),"foreign domain");
        check(!SheetPlatformStatus.facebookLink(a+"\nPENDING"),"incomplete receipt");
        check(!SheetPlatformStatus.facebookLink("https://facebook.com.evil.example/p"),"spoofed domain");
        check(!SheetPlatformStatus.facebookLink("http://facebook.com/post"),"insecure URL");
        check(!SheetPlatformStatus.facebookLink("https://user@facebook.com/post"),"userinfo");
        check(!SheetPlatformStatus.facebookLink(null),"null");
        check(!SheetPlatformStatus.facebookLink(""),"empty");
        check(SheetPlatformStatus.threadsEligible("Đã đăng","",both),"Threads eligible after multi receipt");
        check(SheetPlatformStatus.threadsEligible("Chưa đăng","",both),"Threads eligible before G correction");
        check(!SheetPlatformStatus.threadsEligible("Đã đăng",h,both),"Threads already posted");
        check(!SheetPlatformStatus.threadsEligible("Đã đăng","",a+"\nPENDING"),"Threads blocks malformed I");
        check(!SheetPlatformStatus.fanpageEligible("Đã đăng","",both,""),"no repeat Facebook publication");
        check(!SheetPlatformStatus.fanpageEligible("Chưa đăng","",both,""),"no repeat despite G");
        check(SheetPlatformStatus.fanpageEligible("Đã đăng",h,"",""),"Facebook after Threads");
        check(SheetPlatformStatus.threadsHashStatus("Đã đăng","",both).equals("Chưa đăng"),"old Threads hash preserved");
        check(SheetPlatformStatus.threadsHashStatus("Đã đăng",h,both).equals("Đã đăng"),"do not normalize own published H");
        check(SheetPlatformStatus.threadsHashStatus("Đã đăng","",a+"\nPENDING").equals("Đã đăng"),"invalid receipt does not normalize hash");
        check(SheetPlatformStatus.confirmedStatus("Chưa đăng",false).equals("Chưa đăng"),"no status change without confirmation");
        check(SheetPlatformStatus.confirmedStatus("Chưa đăng",true).equals("Đã đăng"),"confirmed status");
        check(SheetPlatformStatus.confirmedStatus("Tạm dừng",true).equals("Tạm dừng"),"custom status unchanged");
        System.out.println("FANPAGE RECEIPT COMPATIBILITY PASS "+count+"/25");
    }
}
