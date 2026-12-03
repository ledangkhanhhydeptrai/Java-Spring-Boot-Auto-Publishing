package com.socialhub.media.drive;

import java.util.*;

/** Explicit workspace-to-source allowlist. No wildcard, no shared root across tenants. */
public final class DriveWorkspaceRoots {
    private DriveWorkspaceRoots() {}
    public static Map<UUID,Set<String>> parse(String legacyWorkspace,String legacyRoots,String additional) {
        Map<UUID,Set<String>> result=new HashMap<>();
        Set<String> used=new HashSet<>();
        if (!legacyWorkspace.isBlank()) add(result,used,legacyWorkspace,legacyRoots);
        else if (!legacyRoots.isBlank()) throw new IllegalArgumentException("Drive roots require workspace");
        for(String entry:additional.split(";",-1)) {
            if(entry.isBlank()) continue;
            String[] pair=entry.split("=",-1);
            if(pair.length!=2) throw new IllegalArgumentException("Invalid workspace root mapping");
            add(result,used,pair[0],pair[1]);
        }
        return Map.copyOf(result);
    }
    private static void add(Map<UUID,Set<String>> result,Set<String> used,String workspace,String roots) {
        UUID id=UUID.fromString(workspace.strip());
        Set<String> entries=new HashSet<>();
        for(String raw:roots.split(",",-1)) {
            String root=raw.strip(); if(root.isEmpty()) continue;
            if(!DriveMediaPlan.validId(root)||!entries.add(root)||!used.add(root))
                throw new IllegalArgumentException("Invalid or duplicate Drive root mapping");
        }
        if(result.putIfAbsent(id,Set.copyOf(entries))!=null) throw new IllegalArgumentException("Duplicate Drive workspace mapping");
        if(result.size()>100) throw new IllegalArgumentException("Too many Drive workspaces");
    }
}
