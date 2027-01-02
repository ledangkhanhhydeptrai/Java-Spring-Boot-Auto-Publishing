package com.socialhub.media.drive;

import java.util.*;

/** Bounded JVM admission. Generic operations remain exclusive per workspace;
 * only stateless self-hosted Company Threads operations may share a workspace. */
final class DriveMediaAdmission {
    private final int maxActive, maxUploads;
    private final Map<UUID,Integer> shared = new HashMap<>();
    private final Set<UUID> exclusive = new HashSet<>();
    private int active, uploads;
    DriveMediaAdmission(int maxActive,int maxUploads) {
        if(maxActive<1 || maxUploads<1 || maxUploads>maxActive)
            throw new IllegalArgumentException("Invalid media admission limits");
        this.maxActive=maxActive; this.maxUploads=maxUploads;
    }
    Lease tryEnter(UUID workspace,boolean upload){return tryEnter(workspace,upload,false);}
    synchronized Lease tryEnter(UUID workspace,boolean upload,boolean companyShared) {
        Objects.requireNonNull(workspace);
        int count=shared.getOrDefault(workspace,0);
        if(active>=maxActive || (upload && uploads>=maxUploads) || exclusive.contains(workspace)
                || (companyShared?count>=2:count>0)) return null;
        if(companyShared) shared.put(workspace,count+1); else exclusive.add(workspace);
        active++; if(upload) uploads++;
        return new Lease(workspace,upload,companyShared);
    }
    final class Lease implements AutoCloseable {
        private final UUID workspace;
        private final boolean upload, companyShared;
        private boolean closed;
        private Lease(UUID workspace,boolean upload,boolean companyShared){
            this.workspace=workspace; this.upload=upload; this.companyShared=companyShared;
        }
        @Override public void close(){
            synchronized(DriveMediaAdmission.this){
                if(closed)return;
                closed=true;
                if(companyShared) {
                    int n=shared.get(workspace);
                    if(n==1)shared.remove(workspace); else shared.put(workspace,n-1);
                } else exclusive.remove(workspace);
                active--; if(upload)uploads--;
            }
        }
    }
}
