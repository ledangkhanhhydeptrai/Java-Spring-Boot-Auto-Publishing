package com.socialhub.googlesheets.controller;
import com.socialhub.media.drive.DriveMediaPlan;
import java.util.*;
public final class FanpageMediaPartPlanCheck {
    static int checks;
    static UUID workspace=UUID.fromString("00000000-0000-0000-0000-000000000001"), connection=UUID.fromString("00000000-0000-0000-0000-000000000002");
    static DriveMediaPlan.Asset asset(String type,int n) {
        String url="https://res.cloudinary.com/demo/"+(type.equals("IMAGE")?"image":"video")+"/upload/test"+n;
        return new DriveMediaPlan.Asset(url,null,null,"test",null,0,null,null,type,url);
    }
    static List<DriveMediaPlan.Asset> assets(int images,int videos) {
        List<DriveMediaPlan.Asset> list=new ArrayList<>();
        for(int i=0;i<images;i++)list.add(asset("IMAGE",i)); for(int i=0;i<videos;i++)list.add(asset("VIDEO",i)); return list;
    }
    static FanpageMediaPartPlan.Plan plan(List<DriveMediaPlan.Asset> assets,String type,int max) { return FanpageMediaPartPlan.plan(workspace,connection,2,"Content",type,"source",assets,max); }
    static void check(boolean pass){if(!pass)throw new AssertionError("check "+(checks+1));checks++;}
    static void rejects(Runnable r){try{r.run();throw new AssertionError("expected reject");}catch(IllegalArgumentException expected){checks++;}}
    public static void main(String[] args){
        var mixed=plan(assets(5,3),"",10);
        check(mixed.parts().size()==4);check(mixed.images()==5);check(mixed.videos()==3);
        check(mixed.parts().get(0).assets().size()==5);
        check(mixed.parts().subList(1,4).stream().allMatch(p->p.type().equals("VIDEO")&&p.assets().size()==1));
        check(plan(List.of(),"TEXT",10).parts().get(0).type().equals("TEXT"));
        check(plan(assets(21,0),"",10).parts().stream().map(p->p.assets().size()).toList().equals(List.of(10,10,1)));
        check(plan(assets(0,7),"REEL",10).parts().stream().allMatch(p->p.type().equals("REEL")));
        var large=plan(assets(1558,7),"",10);
        check(large.parts().size()==163);
        check(large.parts().stream().mapToInt(p->p.assets().size()).sum()==1565);
        check(large.parts().stream().map(FanpageMediaPartPlan.Part::key).distinct().count()==163);
        check(large.equals(plan(assets(1558,7),"",10)));
        check(!large.fingerprint().equals(plan(assets(1558,7),"",5).fingerprint()));
        var driveAsset=new DriveMediaPlan.Asset("https://drive.google.com/drive/folders/abcdefghijk", "abcdefghijk",null,"file","video/mp4",25,"1","01234567890123456789012345678901","VIDEO",null);
        check(plan(List.of(driveAsset),"",10).parts().get(0).assets().get(0).driveId().equals("abcdefghijk"));
        var changed=new DriveMediaPlan.Asset(driveAsset.sourceUrl(),driveAsset.driveId(),null,"file","video/mp4",25,"2",driveAsset.md5(),"VIDEO",null);
        check(!plan(List.of(driveAsset),"",10).fingerprint().equals(plan(List.of(changed),"",10).fingerprint()));
        rejects(()->plan(assets(5,3),"VIDEO",10)); rejects(()->plan(assets(5,3),"TEXT",10));
        rejects(()->plan(List.of(asset("IMAGE",1),asset("IMAGE",1)),"",10));
        rejects(()->plan(assets(1,1),"",0));rejects(()->plan(assets(1,1),"",11));
        System.out.println("FANPAGE MULTI MEDIA PLANNER PASS: "+checks+" checks");
    }
}
