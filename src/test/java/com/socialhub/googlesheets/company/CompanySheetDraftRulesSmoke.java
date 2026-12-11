package com.socialhub.googlesheets.company;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import static com.socialhub.googlesheets.company.CompanySheetDraftRules.Decision.*;

/** Standalone smoke test using real POI; no network, DB or provider calls. */
public final class CompanySheetDraftRulesSmoke {
    private static int checks;
    private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
    private static List<String> cells(String text,String status,String type,int images){
        List<String> r=new ArrayList<>(Collections.nCopies(25,""));
        r.set(2,text);r.set(6,status);r.set(10,type);
        for(int i=0;i<images;i++)r.set(15+i,"https://res.cloudinary.com/demo/image/upload/v1/photo"+i+".jpg");
        return r;
    }
    private static CompanySheetDraftRules.Decision decide(CompanySheetRows.Row row,Map<Integer,CompanySheetDraftRules.Binding> bindings,Set<String> hashes,Set<String> seen,boolean exists,boolean account){
        return CompanySheetDraftRules.decide(row,bindings,hashes,seen,exists,account);
    }
    public static void main(String[] args)throws Exception{
        checks=0;
        var row=CompanySheetRows.parse(2,cells("Nội dung", "Đăng", "Multi photo",10));
        check(row.reason()==CompanySheetRows.Reason.ELIGIBLE,"10 photos");
        check(decide(row,Map.of(),Set.of(),new HashSet<>(),false,true)==READY,"ready");
        check(decide(row,Map.of(),Set.of(),new HashSet<>(),false,false)==NO_ACCOUNT,"no account");
        check(decide(row,Map.of(),Set.of(),new HashSet<>(),true,true)==DUPLICATE_CONTENT,"existing content");
        check(decide(row,Map.of(),Set.of(),new HashSet<>(Set.of(row.content())),false,true)==DUPLICATE_CONTENT,"same batch content");
        check(decide(row,Map.of(),Set.of(row.fingerprint()),new HashSet<>(),false,true)==DUPLICATE_SOURCE,"moved source row");
        var binding=new CompanySheetDraftRules.Binding(2,row.fingerprint(),true);
        check(decide(row,Map.of(2,binding),Set.of(),new HashSet<>(),false,true)==ALREADY_IMPORTED,"existing source row");
        check(decide(row,Map.of(2,new CompanySheetDraftRules.Binding(2,"old",true)),Set.of(),new HashSet<>(),false,true)==SOURCE_CHANGED,"changed source row");
        check(decide(row,Map.of(2,new CompanySheetDraftRules.Binding(2,row.fingerprint(),false)),Set.of(),new HashSet<>(),false,true)==POST_REMOVED,"tombstone");
        check(decide(CompanySheetRows.parse(3,cells("x","Hoàn thành","Single photo",1)),Map.of(),Set.of(),new HashSet<>(),false,true)==NOT_ELIGIBLE,"completed");
        check(decide(CompanySheetRows.parse(3,cells("x","","Single photo",1)),Map.of(),Set.of(),new HashSet<>(),false,true)==NOT_ELIGIBLE,"unapproved");
        check(decide(CompanySheetRows.parse(3,cells("a".repeat(32768),"Đăng","Single photo",1)),Map.of(),Set.of(),new HashSet<>(),false,true)==CELL_TOO_LARGE,"oversized cell");
        check(CompanySheetDraftRules.explicitType(row).equals("IMAGE"),"legacy carousel media type");
        check(CompanySheetDraftRules.expectedTypes(row).size()==10,"all expected image types");
        check(CompanySheetDraftRules.mediaCell(row).lines().count()==10,"all media URLs");
        check(!CompanySheetDraftRules.fingerprint(List.of("ab","c")).equals(CompanySheetDraftRules.fingerprint(List.of("a","bc"))),"framed fingerprint");
        check(CompanySheetDraftRules.fingerprint(List.of("a")).equals(CompanySheetDraftRules.fingerprint(List.of("a"))),"stable fingerprint");
        UUID id=UUID.fromString("b263ae20-658b-4c67-b800-c58a1380f722");
        check(CompanySheetDraftRules.workbookTab(id).length()==31,"valid Excel tab length");
        var video=cells("Video content", "Đăng", "Reel",0);video.set(14,"https://res.cloudinary.com/demo/video/upload/v1/video.mp4");
        var reel=CompanySheetRows.parse(301,video);
        check(reel.reason()==CompanySheetRows.Reason.ELIGIBLE,"reel");
        check(CompanySheetDraftRules.expectedTypes(reel).equals(List.of("REEL")),"reel type");
        check(CompanySheetDraftRules.supportedGroupMedia(row),"Group accepts 10 photos structurally");
        check(CompanySheetDraftRules.supportedGroupMedia(CompanySheetRows.parse(2,cells("photo","Đăng","Single photo",1))),"Group accepts one photo");
        check(!CompanySheetDraftRules.supportedGroupMedia(reel),"Group Reel unsupported; no silent conversion");
        video.set(10,"Video");
        var groupVideo=CompanySheetRows.parse(302,video);
        check(CompanySheetDraftRules.supportedGroupMedia(groupVideo),"Group accepts normal video");
        check(CompanySheetDraftRules.expectedTypes(groupVideo).equals(List.of("VIDEO")),"Group ordinary video type");
        check(!CompanySheetDraftRules.supportedGroupMedia(CompanySheetRows.parse(2,cells("photo","Hoàn thành","Single photo",1))),"completed excluded");
        check(!CompanySheetDraftRules.supportedGroupMedia(CompanySheetRows.parse(2,cells("text","Đăng","",0))),"text only excluded");
        try(var groupWorkbook=new XSSFWorkbook(CompanySheetDraftService.workbook(id,List.of(groupVideo)).getInputStream())){
            check(groupWorkbook.getSheetAt(0).getRow(301).getCell(9).getStringCellValue().equals("VIDEO"),"Group workbook retains ordinary video");
        }
        var file=CompanySheetDraftService.workbook(id,List.of(row,reel));
        try(var wb=new XSSFWorkbook(file.getInputStream())){
            var sheet=wb.getSheetAt(0);
            check(sheet.getLastRowNum()==300,"physical row 301 preserved");
            check(sheet.getRow(1).getCell(3).getStringCellValue().lines().count()==10,"workbook ten media URLs");
            check(sheet.getRow(1).getCell(6).getStringCellValue().equals("Chưa đăng"),"internal legacy approval status");
            check(sheet.getRow(1).getCell(5)==null,"no source schedule");
            check(sheet.getRow(300).getCell(9).getStringCellValue().equals("REEL"),"workbook reel type");
            check(sheet.getRow(300).getCell(1).getStringCellValue().equals("Video content"),"workbook content");
            check(sheet.getRow(299)==null,"no spurious rows");
        }
        System.out.println("COMPANY DRAFT RULES + POI WORKBOOK PASS: "+checks);
    }
}
