package com.socialhub.googlesheets.controller;

import com.socialhub.googlesheets.service.FanpageMediaSource;
import com.socialhub.googlesheets.service.SheetPlatformStatus;
import java.util.*;
import java.time.*;

/** Pure checks for live source snapshots and selection; provider-independent. */
public final class FanpageDispatchCheck {
    private static int checks;
    private static void check(boolean b,String label){if(!b)throw new AssertionError(label);checks++;}
    public static void main(String[] args){
        String image="https://res.cloudinary.com/demo/image/upload/a.jpg",video="https://res.cloudinary.com/demo/video/upload/b.mp4";
        String drive="https://drive.google.com/drive/folders/1Mx-OaPfBdHfMde5PYnXWRAoh020II-Tx";
        List<String> header=Arrays.asList("STT","Nội dung","Topic","Ảnh 1","Ảnh 2","Ngày đăng","Trạng thái","Link bài đã đăng","Link Facebook","","","","Loại media");
        var row=new ArrayList<>(List.of("1","content","Page",image,video,"01/12/2026","Chưa đăng","","","","","",""));
        var id=UUID.randomUUID();var page=List.of(new FanpageSheetBatchRows.Page(id,"Page"));
        var rows=List.of(new FanpageSheetBatchRows.Row(2,row));
        check(FanpageSheetBatchRows.header(header),"existing header");
        check(FanpageSheetBatchRows.select(rows,page,Set.of(),12).groups().isEmpty(),"legacy mixed disabled");
        check(FanpageSheetBatchRows.select(rows,page,Set.of(),12,true).groups().get(id).size()==1,"mixed import enabled");
        check(FanpageSheetBatchRows.select(rows,page,Set.of("content"),12,true).groups().isEmpty(),"no duplicate parent");
        var baseline=FanpageMediaSource.hash(header,row);
        row.set(6,"Đã đăng");row.set(7,"https://www.threads.com/@test/post/abc");
        check(baseline.equals(FanpageMediaSource.hash(header,row)),"Threads status/link does not mutate source");
        check(FanpageSheetBatchRows.select(rows,page,Set.of(),12,true).groups().get(id).size()==1,"Threads link not Fanpage exclusion");
        String receipts="https://www.facebook.com/123_456\nhttps://www.facebook.com/123_789";
        row.set(8,receipts);
        check(baseline.equals(FanpageMediaSource.hash(header,row)),"Fanpage links excluded from source hash");
        check(FanpageSheetBatchRows.select(rows,page,Set.of(),12,true).groups().isEmpty(),"existing I blocks import");
        check(SheetPlatformStatus.facebookLink(receipts),"multiple receipts recognized");
        check(SheetPlatformStatus.threadsEligible("Đã đăng","",receipts),"Threads still eligible");
        row.set(8,"");row.set(3,drive);row.set(4,"");
        check(!baseline.equals(FanpageMediaSource.hash(header,row)),"source media edit detected");
        check(FanpageSheetBatchRows.select(rows,page,Set.of(),12,true).groups().get(id).size()==1,"Drive folder source importable");
        var folderHash=FanpageMediaSource.hash(header,row);row.set(12,"VIDEO");
        check(!folderHash.equals(FanpageMediaSource.hash(header,row)),"media type edit detected");
        check(FanpageSheetBatchRows.select(rows,page,Set.of(),12,true).groups().get(id).size()==1,"Drive actual type resolved later");
        row.set(12,"");row.set(5,"02/12/2026");
        check(!folderHash.equals(FanpageMediaSource.hash(header,row)),"date edit detected");
        var many=new ArrayList<Instant>();Instant start=Instant.parse("2026-12-02T14:21:00Z");
        for(int i=0;i<50;i++){var batch=FanpageMediaPreparationRules.slots(start,4,5,100,many);many.addAll(batch);}
        check(many.size()==200 && new HashSet<>(many).size()==200,"50 mixed rows, 200 actual posts");
        var dates=new HashMap<LocalDate,Integer>();var vn=ZoneId.of("Asia/Ho_Chi_Minh");
        for(var t:many)dates.merge(t.atZone(vn).toLocalDate(),1,Integer::sum);
        check(dates.values().stream().allMatch(x->x<=100),"actual daily quota");
        check(java.util.stream.IntStream.range(1,many.size()).allMatch(i->Duration.between(many.get(i-1),many.get(i)).toMinutes()>=5),"actual gap");
        System.out.println("FANPAGE DISPATCH SOURCE AND SCHEDULE PASS "+checks+"/"+checks);
    }
}
