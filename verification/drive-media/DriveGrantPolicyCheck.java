package com.socialhub.media.drive;
import java.util.*;
public final class DriveGrantPolicyCheck {
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);System.out.println("PASS "+name);}
    static DriveGrantPolicy.Entry entry(String root,boolean own,boolean foreign,boolean revoked,boolean shared,boolean sharedRevoked){return new DriveGrantPolicy.Entry(root,own,foreign,revoked,shared,sharedRevoked);}
    public static void main(String[] args){
        var direct=entry("a",true,false,false,false,false);
        var foreign=entry("b",false,true,false,false,false);
        var shared=entry("c",false,true,false,true,false);
        var revoked=entry("d",false,true,false,false,true);
        var grants=DriveGrantPolicy.resolve(List.of(direct,foreign,shared,revoked));
        check(grants.allowed().equals(Set.of("a","c")),"own and explicitly shared roots only");
        check(grants.denied().equals(Set.of("b","d")),"foreign and revoked roots denied");
        check(DriveGrantPolicy.resolve(List.of(shared,entry("c",false,false,true,false,false))).denied().contains("c"),"own revocation overrides shared right");
        check(DriveGrantPolicy.resolve(List.of(entry("c",false,false,false,false,true))).denied().contains("c"),"source approval revoked denies share");
        check(DriveGrantPolicy.resolve(List.of(entry("c",false,false,false,false,false))).allowed().isEmpty(),"pending is not authorization");
        Map<String,DriveFolderGrant.Node> nodes=new HashMap<>();
        nodes.put("f",new DriveFolderGrant.Node("f",null,true));
        nodes.put("nested",new DriveFolderGrant.Node("nested","f",true));
        for(int i=0;i<1000;i++)nodes.put("image"+i,new DriveFolderGrant.Node("image"+i,"nested",false));
        nodes.put("private",new DriveFolderGrant.Node("private","nested",false));
        var folder=DriveGrantPolicy.resolve(List.of(entry("f",false,true,false,true,false),entry("private",false,true,false,false,false)));
        check(java.util.stream.IntStream.range(0,1000).allMatch(i->DriveFolderGrant.allowed("image"+i,null,folder.allowed(),folder.denied(),(id,key)->nodes.get(id))),"1000 files inherit explicitly shared folder");
        check(!DriveFolderGrant.allowed("private",null,folder.allowed(),folder.denied(),(id,key)->nodes.get(id)),"independently reserved child remains denied");
        nodes.put("image0",new DriveFolderGrant.Node("image0",null,false));
        check(!DriveFolderGrant.allowed("image0",null,folder.allowed(),folder.denied(),(id,key)->nodes.get(id)),"moved file loses inherited access");
    }
}
