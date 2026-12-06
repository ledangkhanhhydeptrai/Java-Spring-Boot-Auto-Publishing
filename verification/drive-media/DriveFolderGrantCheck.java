package com.socialhub.media.drive;

import java.util.*;

/** Provider-free regression checks; run with DriveFolderGrant.java. */
public final class DriveFolderGrantCheck {
    private static int passed;
    private static void check(boolean condition,String name){if(!condition)throw new AssertionError(name);passed++;System.out.println("PASS "+name);}
    public static void main(String[] args){
        Map<String,DriveFolderGrant.Node> tree=new HashMap<>();
        tree.put("folderA",new DriveFolderGrant.Node("folderA",null,true));
        tree.put("folderB",new DriveFolderGrant.Node("folderB",null,true));
        tree.put("child",new DriveFolderGrant.Node("child","folderA",true));
        tree.put("photo",new DriveFolderGrant.Node("photo","child",false));
        tree.put("other",new DriveFolderGrant.Node("other","folderB",false));
        DriveFolderGrant.Lookup lookup=(id,key)->tree.get(id);
        Set<String> a=Set.of("folderA"), b=Set.of("folderB");
        check(DriveFolderGrant.allowed("folderA",null,a,b,lookup),"explicit approved folder");
        check(DriveFolderGrant.allowed("photo",null,a,b,lookup),"nested source inherits approved folder");
        check(!DriveFolderGrant.allowed("other",null,a,b,lookup),"other workspace denied");
        check(!DriveFolderGrant.allowed("photo",null,Set.of(),Set.of(),lookup),"readable source is not itself a grant");
        check(!DriveFolderGrant.allowed("photo",null,a,Set.of("child"),lookup),"revoked intermediate folder blocks descendants");
        check(!DriveFolderGrant.allowed("folderA",null,a,a,lookup),"deny overrides explicit grant");
        check(!DriveFolderGrant.allowed("photo",null,a,Set.of("photo"),lookup),"explicit revoked asset blocks inheritance");
        check(!DriveFolderGrant.allowed("missing",null,a,b,lookup),"missing metadata fails closed");
        check(DriveFolderGrant.memberOf("photo",null,"child",b,lookup),"live asset belongs to submitted root");
        tree.put("photo",new DriveFolderGrant.Node("photo","folderB",false));
        check(!DriveFolderGrant.memberOf("photo",null,"child",b,lookup),"moved asset is not a member of old root");
        check(!DriveFolderGrant.allowed("photo",null,a,b,lookup),"moved asset loses inherited grant");
        tree.put("photo",new DriveFolderGrant.Node("photo","child",false));
        tree.put("child",new DriveFolderGrant.Node("child","photo",true));
        check(!DriveFolderGrant.allowed("photo",null,a,b,lookup),"cycle fails closed");
        tree.put("child",new DriveFolderGrant.Node("child",null,false));
        check(!DriveFolderGrant.allowed("photo",null,Set.of("child"),b,lookup),"non-folder cannot authorize a child");
        check(!DriveFolderGrant.allowed("photo",null,a,b,(id,key)->new DriveFolderGrant.Node("different",null,true)),"mismatched provider ID rejected");
        tree.put("photo",new DriveFolderGrant.Node("photo","child",false));tree.put("child",new DriveFolderGrant.Node("child","folderA",true));
        for(int i=0;i<1000;i++)tree.put("asset"+i,new DriveFolderGrant.Node("asset"+i,"child",false));
        check(java.util.stream.IntStream.range(0,1000).allMatch(i->DriveFolderGrant.allowed("asset"+i,null,a,b,lookup)),"1000 simulated files inherit one grant");
        System.out.println("Passed "+passed+" checks");
    }
}
