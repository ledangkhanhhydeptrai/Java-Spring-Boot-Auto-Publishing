package com.socialhub.media.drive;
import java.util.*;
public class DriveThreadsImportRulesCheck {
    static int checks;
    static void check(boolean yes){if(!yes)throw new AssertionError("check "+(checks+1));checks++;}
    static void reject(Runnable r){try{r.run();throw new AssertionError("expected rejection");}catch(IllegalArgumentException e){checks++;}}
    static DriveThreadsImportRules.Asset a(String type,int ordinal){return new DriveThreadsImportRules.Asset("source"+ordinal,"delivery"+ordinal,type,"key"+ordinal,ordinal);}
    public static void main(String[] args){
        var image=a("IMAGE",1);var video=a("VIDEO",1);var second=a("IMAGE",2);
        check(DriveThreadsImportRules.validate(List.of(image,second),"").equals(List.of(image,second)));
        check(DriveThreadsImportRules.validate(List.of(image,second),"image").size()==2);
        check(DriveThreadsImportRules.validate(List.of(video),"VIDEO").getFirst().type().equals("VIDEO"));
        var reel=DriveThreadsImportRules.validate(List.of(video),"REEL").getFirst();
        check(reel.type().equals("REEL")&&reel.sourceOrdinal()==video.sourceOrdinal()&&reel.mappingKey().equals(video.mappingKey()));
        check(DriveThreadsImportRules.validate(Collections.nCopies(20,image),"").size()==20);
        reject(()->DriveThreadsImportRules.validate(Collections.nCopies(21,image),""));
        reject(()->DriveThreadsImportRules.validate(List.of(),""));
        reject(()->DriveThreadsImportRules.validate(List.of(image,video),""));
        reject(()->DriveThreadsImportRules.validate(List.of(video,video),"VIDEO"));
        reject(()->DriveThreadsImportRules.validate(List.of(image),"REEL"));
        reject(()->DriveThreadsImportRules.validate(List.of(video),"IMAGE"));
        reject(()->DriveThreadsImportRules.validate(List.of(image),"TEXT"));
        reject(()->DriveThreadsImportRules.validate(List.of(a("OTHER",1)),""));
        System.out.println(checks+" Threads import rules checks PASS");
    }
}
