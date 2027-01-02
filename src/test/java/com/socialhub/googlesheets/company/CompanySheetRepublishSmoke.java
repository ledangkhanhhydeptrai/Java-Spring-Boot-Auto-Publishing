package com.socialhub.googlesheets.company;
import java.util.*;
public final class CompanySheetRepublishSmoke {
    private static final List<String> HEADER=List.of("Duyệt Đăng","","","","","Link bài viết","Thời gian đăng");
    private static List<String> row(String g,String l,String m){return List.of(g,"","","","",l,m);}
    private static void check(boolean b){if(!b)throw new AssertionError();}
    private static void reject(Runnable r){try{r.run();}catch(IllegalArgumentException e){return;}throw new AssertionError("Expected rejection");}
    public static void main(String[] args){
        var approval=List.of(List.of("Duyệt Đăng"),List.of("Đăng"),List.of(""),List.of("Hoàn thành"),List.of("Đăng"));
        var clear=List.of(HEADER,row("Đăng","",""),row("","",""),row("Hoàn thành","old","time"),row("Đăng","",""));
        var scan=CompanySheetRepublishRules.scan(approval,clear,approval);
        check(scan.approved()==2 && scan.blockedResults()==0);
        var blocked=new ArrayList<>(clear);blocked.set(4,row("Đăng","","time"));
        var bad=CompanySheetRepublishRules.scan(approval,blocked,approval);
        check(bad.blockedResults()==1 && !bad.fingerprint().equals(scan.fingerprint()));
        blocked.set(4,row("Đăng","link",""));check(CompanySheetRepublishRules.scan(approval,blocked,approval).blockedResults()==1);
        reject(()->CompanySheetRepublishRules.scan(approval,clear,List.of(List.of("Duyệt Đăng"),List.of("Đăng"))));
        reject(()->CompanySheetRepublishRules.scan(approval,clear.subList(0,4),approval));
        var wrong=new ArrayList<>(clear);wrong.set(0,List.of("G","L","M"));
        reject(()->CompanySheetRepublishRules.scan(approval,wrong,approval));
        var twenty=new ArrayList<List<String>>();twenty.add(List.of("Duyệt Đăng"));
        var rows=new ArrayList<List<String>>();rows.add(HEADER);
        for(int i=0;i<20;i++){twenty.add(List.of("Đăng"));rows.add(row("Đăng","",""));}
        check(CompanySheetRepublishRules.scan(twenty,rows,twenty).approved()==20);
        System.out.println("REPUBLISH SCAN PASS: 20 rows, sparse approval, result blocking, stale snapshot");
    }
}
