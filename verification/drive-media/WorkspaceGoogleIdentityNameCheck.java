package com.socialhub.media.drive;
import java.util.*;
public class WorkspaceGoogleIdentityNameCheck {
    public static void main(String[] args){
        var seen=new HashSet<String>();
        for(int i=0;i<10000;i++){
            UUID w=UUID.randomUUID();String id=WorkspaceGoogleIdentityName.accountId(w);
            if(!id.matches("ws-[0-9a-v]{26}")||!seen.add(id)||!id.equals(WorkspaceGoogleIdentityName.accountId(w)))throw new AssertionError("ID");
        }
        if(WorkspaceGoogleIdentityName.accountId(new UUID(0,0)).equals(WorkspaceGoogleIdentityName.accountId(new UUID(-1,-1))))throw new AssertionError("edge collision");
        try{WorkspaceGoogleIdentityName.email(UUID.randomUUID(),"evil.example");throw new AssertionError("invalid project accepted");}catch(IllegalArgumentException expected){}
        System.out.println("IDENTITY NAME CHECK PASS: 10000 UUIDs, edge values, invalid project");
    }
}
