package com.socialhub.media.drive;

import java.util.*;

/** Pure, bounded lineage check. Never infers authorization from service-account readability alone. */
final class DriveFolderGrant {
    record Node(String id, String parent, boolean folder) {}
    interface Lookup { Node get(String id, String key); }
    private DriveFolderGrant() {}
    static boolean allowed(String id,String key,Set<String> granted,Set<String> denied,Lookup lookup) {
        if(denied.contains(id)) return false;
        if(granted.contains(id)) return true; // explicit independently approved root
        if(granted.isEmpty()) return false;
        Set<String> visited=new HashSet<>();
        String cursor=id;
        for(int depth=0;depth<=20;depth++) {
            if(cursor==null || denied.contains(cursor) || !visited.add(cursor))return false;
            Node node=lookup.get(cursor,depth==0?key:null);
            if(node==null || !cursor.equals(node.id()) || (depth>0&&!node.folder()))return false;
            if(depth>0 && granted.contains(cursor))return true;
            cursor=node.parent();
        }
        return false;
    }
    static boolean memberOf(String id,String key,String root,Set<String> denied,Lookup lookup) {
        return allowed(id,key,Set.of(root),denied,lookup);
    }
}
