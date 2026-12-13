package com.socialhub.googlesheets.company;

import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetDraftRules.Decision.*;

public final class CompanySheetRescanMappingSmoke {
    private static int checks;
    private static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;}
    private static CompanySheetRows.Row image(int n,String url){
        var cells=new ArrayList<>(Collections.nCopies(25,""));
        cells.set(2,"Caption A");cells.set(6,"Đăng");cells.set(10,"Single Photo");cells.set(15,url);
        return CompanySheetRows.parse(n,cells);
    }
    public static void main(String[] args){
        checks=0;
        String a="https://drive.google.com/file/d/testImageId001/view";
        String alias="https://drive.google.com/open?id=testImageId001";
        String b="https://drive.google.com/file/d/testImageId002/view";
        var r=image(2,a);var different=image(3,b);var same=image(4,alias);
        check(r.reason()==CompanySheetRows.Reason.ELIGIBLE,"valid image");
        check(CompanySheetDraftRules.contentMediaIdentity(r).equals(CompanySheetDraftRules.contentMediaIdentity(same)),"same Drive file alias");
        check(!CompanySheetDraftRules.contentMediaIdentity(r).equals(CompanySheetDraftRules.contentMediaIdentity(different)),"different media");
        check(CompanySheetDraftRules.existingBlocks(r,true,List.of(alias)),"same managed media blocked");
        check(!CompanySheetDraftRules.existingBlocks(r,true,List.of(b)),"different managed media allowed");
        check(CompanySheetDraftRules.existingBlocks(r,false,List.of(b)),"unknown legacy remains blocked");
        check(CompanySheetDraftRules.existingBlocks(r,true,Arrays.asList((String)null)),"unknown URL blocked");
        check(CompanySheetDraftRules.existingBlocks(r,true,List.of()),"missing media evidence blocked");
        Set<String> seen=new HashSet<>();
        check(CompanySheetDraftRules.decide(r,Map.of(),Set.of(),seen,false,true,true)==READY,"new image");
        check(CompanySheetDraftRules.decide(different,Map.of(),Set.of(),seen,false,true,true)==READY,"second image different media");
        check(CompanySheetDraftRules.decide(same,Map.of(),Set.of(),seen,false,true,true)==DUPLICATE_CONTENT,"same asset blocked");
        var binding=new CompanySheetDraftRules.Binding(2,r.fingerprint(),true);
        check(CompanySheetDraftRules.decide(r,Map.of(2,binding),Set.of(),new HashSet<>(),false,true,true)==ALREADY_IMPORTED,"rescan existing row");
        check(CompanySheetDraftRules.decide(r,Map.of(2,new CompanySheetDraftRules.Binding(2,r.fingerprint(),false)),Set.of(),new HashSet<>(),false,true,true)==POST_REMOVED,"deleted post not silently recreated");
        var header=List.of("Account_key","Threads_username","Threads_User_Id");
        var lookup=CompanySheetAccountMappingRules.parse(List.of(header,List.of("1","account_a","12345678901234567"),
            List.of("2","account_b","22345678901234567"),List.of("3","account_a","12345678901234567"),
            List.of("4","account_a","123"),List.of("4","account_b","456"),List.of("5","account_b","2.23E16")));
        check(CompanySheetAccountMappingRules.resolve(lookup,"","1").target().externalId().equals("12345678901234567"),"key exact 17 digit ID");
        check(CompanySheetAccountMappingRules.resolve(lookup,"12345678901234567","3").state().equals("MAPPED"),"same account multiple keys");
        check(CompanySheetAccountMappingRules.resolve(lookup,"22345678901234567","1").state().equals("PAGE_ID_MISMATCH"),"wrong page blocked");
        check(CompanySheetAccountMappingRules.resolve(lookup,"","4").target()==null,"ambiguous key blocked");
        check(CompanySheetAccountMappingRules.resolve(lookup,"","5").target()==null,"rounded ID blocked");
        check(CompanySheetAccountMappingRules.resolve(lookup,"","6").target()==null,"unknown key blocked");
        check(CompanySheetAccountMappingRules.resolve(lookup,"12345678901234567","").target()==null,"missing key blocked");
        var other=CompanySheetAccountMappingRules.parse(List.of(header,List.of("1","other_brand","999")));
        check(CompanySheetAccountMappingRules.resolve(other,"","1").target().externalId().equals("999"),"separate Brand lookup");
        try{CompanySheetAccountMappingRules.parse(List.of(List.of("bad")));throw new AssertionError("bad header");}catch(IllegalArgumentException expected){checks++;}
        var approvals=new ArrayList<List<String>>(Collections.nCopies(17000,List.of()));
        approvals.set(0,List.of("Duyệt Đăng")); approvals.set(126,List.of("Chờ duyệt"));approvals.set(130,List.of("Đăng"));approvals.set(16999,List.of("Đăng"));
        check(CompanySheetDiscoveryRules.nextApprovedRow(approvals,127)==131,"skip unapproved row");
        check(CompanySheetDiscoveryRules.nextApprovedRow(approvals,132)==17000,"sparse later approved row");
        check(CompanySheetDiscoveryRules.nextApprovedRow(approvals,17001)==null,"actual approval end");
        check(CompanySheetDiscoveryRules.afterPage(null).nextRow()==2,"cycle returns to start");
        approvals.set(126,List.of("Đăng"));
        check(CompanySheetDiscoveryRules.nextApprovedRow(approvals,2)==127,"new approval in prior row found on rescan");
        try{CompanySheetDiscoveryRules.nextApprovedRow(List.of(List.of("Wrong header")),2);throw new AssertionError("approval bad header");}catch(IllegalArgumentException expected){checks++;}
        System.out.println("Company Sheet rescan/mapping: "+checks+" PASS");
    }
}
