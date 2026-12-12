package com.socialhub.googlesheets.company;

import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetApprovalRules.*;

public final class CompanySheetApprovalSmoke {
    private static int checks;
    private static void check(boolean result) { checks++; if(!result) throw new AssertionError("check "+checks); }
    private static List<String> cells(String status, String type) {
        var c=new ArrayList<>(Collections.nCopies(25,""));
        c.set(2,"Nội dung kiểm thử"); c.set(6,status); c.set(10,type);
        if(type.equals("Video") || type.equals("Reels")) c.set(14,"https://drive.google.com/file/d/123456789012345/view");
        if(type.equals("Single Photo") || type.equals("Multiple Photos")) c.set(15,"https://drive.google.com/file/d/123456789012346/view");
        if(type.equals("Multiple Photos")) c.set(16,"https://drive.google.com/file/d/123456789012347/view");
        return c;
    }
    private static List<String> edit(List<String> c,int col,String value) {var copy=new ArrayList<>(c); copy.set(col,value);return copy;}
    public static void main(String[] args) {
        check(status(" ĐĂNG ")==Status.APPROVED); check(status("Chờ duyệt")==Status.WAITING);
        check(status("Hoàn thành")==Status.COMPLETED); check(status("Lỗi đăng tải")==Status.FAILED);
        check(status("")==Status.UNKNOWN); check(status(null)==Status.UNKNOWN); check(status("Processing")==Status.UNKNOWN);
        for(String type:List.of("Video","Reels","Single Photo","Multiple Photos","Text")) {
            var row=cells("Đăng",type); var parsed=CompanySheetRows.parse(6,row); String fp=parsed.fingerprint();
            check(parsed.reason()==CompanySheetRows.Reason.ELIGIBLE); check(fp!=null);
            check(CompanySheetRows.parse(6,edit(row,6,"Chờ duyệt")).reason()==CompanySheetRows.Reason.NOT_APPROVED);
            check(CompanySheetRows.parse(6,edit(row,6,"Lỗi đăng tải")).reason()==CompanySheetRows.Reason.NOT_APPROVED);
            check(CompanySheetRows.parse(6,edit(row,6,"Hoàn thành")).reason()==CompanySheetRows.Reason.COMPLETED);
            check(CompanySheetRows.parse(6,edit(row,11,"existing")).reason()==CompanySheetRows.Reason.EXISTING_LINK);
            check(failurePlan(6,fp,row,false)==FailurePlan.WRITE);
            check(failurePlan(6,fp,edit(row,6,"Lỗi đăng tải"),false)==FailurePlan.ALREADY_WRITTEN);
            check(failurePlan(6,fp,edit(row,6,"Chờ duyệt"),false)==FailurePlan.HOLD);
            check(failurePlan(6,fp,edit(row,6,"Hoàn thành"),false)==FailurePlan.HOLD);
            check(failurePlan(6,fp,edit(row,6,""),false)==FailurePlan.HOLD);
            check(failurePlan(6,fp,edit(row,11,"existing"),false)==FailurePlan.HOLD);
            check(failurePlan(6,fp,edit(row,12,"12/12/2026 13:12:11"),false)==FailurePlan.HOLD);
            check(failurePlan(6,fp,edit(row,2,"Edited"),false)==FailurePlan.HOLD);
            check(failurePlan(6,fp,row,true)==FailurePlan.HOLD);
            check(failurePlan(6,null,row,false)==FailurePlan.HOLD);
            check(failurePlan(1,fp,row,false)==FailurePlan.HOLD);
        }
        System.out.println("CompanySheetApproval: "+checks+" checks PASS");
    }
}
