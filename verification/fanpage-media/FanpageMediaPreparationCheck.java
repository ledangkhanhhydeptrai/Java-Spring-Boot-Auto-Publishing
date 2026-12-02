package com.socialhub.googlesheets.controller;
import com.socialhub.media.drive.DriveMediaPlan;
import java.time.*;
import java.util.*;
import static com.socialhub.googlesheets.controller.FanpageMediaPreparationRules.*;
public class FanpageMediaPreparationCheck {
    static int passed;
    static void check(boolean ok,String msg){if(!ok) throw new AssertionError(msg);passed++;}
    static void rejects(Runnable r){try{r.run();throw new AssertionError("Expected rejection");}catch(IllegalArgumentException expected){passed++;}}
    static Receipt receipt(int n){return new Receipt(n,"PUBLISHED","id"+n,"https://www.facebook.com/post"+n);}
    public static void main(String[] args){
        var t=Instant.parse("2026-12-02T10:00:00Z");
        var scheduled=slots(t,4,5,100,List.of());
        check(scheduled.size()==4&&scheduled.get(3).equals(t.plusSeconds(900)),"4 actual posts, 5 min gap");
        check(slots(t,1,5,100,List.of(t)).getFirst().equals(t.plusSeconds(300)),"occupied exact slot");
        check(slots(t,1,5,100,List.of(t.plusSeconds(120))).getFirst().equals(t.plusSeconds(420)),"conflicting future slot");
        check(slots(t,1,5,100,List.of(t.minusSeconds(120))).getFirst().equals(t.plusSeconds(180)),"conflicting previous slot");
        check(slots(t,2,5,1,List.of()).get(1).equals(Instant.parse("2026-12-02T17:00:00Z")),"daily rollover Vietnam");
        check(slots(t,1,5,2,List.of(t.minusSeconds(600),t.minusSeconds(1200))).getFirst().equals(Instant.parse("2026-12-02T17:00:00Z")),"existing jobs count toward quota");
        check(slots(t,1,5,2,List.of(t.minusSeconds(600),t.minusSeconds(600))).getFirst().equals(Instant.parse("2026-12-02T17:00:00Z")),"count different jobs sharing same timestamp");
        check(slots(t,163,5,100,List.of()).size()==163,"large source actual posts");
        rejects(()->slots(t,5000,5,100,List.of())); rejects(()->slots(t,1,0,100,List.of()));
        check(completedLinks(2,List.of(receipt(2),receipt(1))).orElseThrow().equals(receipt(1).url()+"\n"+receipt(2).url()),"ordered aggregate");
        check(completedLinks(4,List.of(receipt(1))).isEmpty(),"partial no writeback");
        check(completedLinks(2,List.of(receipt(1),receipt(1))).isEmpty(),"duplicate rejected");
        check(completedLinks(1,List.of(new Receipt(1,"NEEDS_REVIEW","id","https://facebook.com/post"))).isEmpty(),"unknown publication");
        check(completedLinks(1,List.of(new Receipt(1,"PUBLISHED","id","https://evil.example/post"))).isEmpty(),"foreign URL");
        check(completedLinks(1,List.of(new Receipt(1,"PUBLISHED","id","https://facebook.com/post\nhttps://facebook.com/other"))).isEmpty(),"invalid receipt");
        check(completedLinks(1,List.of(new Receipt(1,"PUBLISHED","","https://facebook.com/post"))).isEmpty(),"missing external ID");
        check(completedLinks(1,List.of(new Receipt(1,"PUBLISHED","id","https://facebook.com/"+"a".repeat(50000)))).isEmpty(),"no truncation");
        var workspace=UUID.randomUUID(); var a=new DriveMediaPlan.Asset("source","drive123456789",null,"image","image/png",20,"1","0123456789abcdef0123456789abcdef","IMAGE",null);
        var b=new DriveMediaPlan.Asset("other source",a.driveId(),null,"other name",a.mime(),a.size(),a.version(),a.md5(),a.type(),null);
        check(key(workspace,a).equals(key(workspace,b)),"cache reuse across rows");
        check(!key(workspace,a).equals(key(UUID.randomUUID(),a)),"workspace isolation");
        check(validUrl("IMAGE","https://res.cloudinary.com/cloud/image/upload/test.png"),"valid image");
        check(!validUrl("IMAGE","https://res.cloudinary.com/cloud/video/upload/test.mp4"),"reject wrong type");
        check(validUrl("VIDEO","https://res.cloudinary.com/cloud/video/upload/test.mp4"),"valid video");
        check(!validUrl("VIDEO",null),"null URL rejected");
        System.out.println("FANPAGE PREPARATION RULES PASS "+passed+"/"+passed);
    }
}
