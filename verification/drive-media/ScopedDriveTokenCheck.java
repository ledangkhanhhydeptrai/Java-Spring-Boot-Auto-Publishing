package com.socialhub.media.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.socialhub.common.ApiException;
import java.lang.reflect.Field;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline guard test: every request stops before HTTP. No real credentials or Google calls. */
public final class ScopedDriveTokenCheck {
    private static final String ID="valid_test_drive_id_123";
    private static final class Sentinel extends RuntimeException {}
    private static void flag(WorkspaceGoogleIdentityService service,String name,boolean value)throws Exception{
        Field f=WorkspaceGoogleIdentityService.class.getDeclaredField(name);f.setAccessible(true);f.setBoolean(service,value);
    }
    private static void rejected(WorkspaceGoogleIdentityService service){
        try{service.workspaceDriveToken(UUID.randomUUID());throw new AssertionError("Guard did not reject");}
        catch(ApiException e){if(e.status.value()!=503)throw new AssertionError("Unexpected guard status");}
    }
    public static void main(String[] args)throws Exception{
        var base=new GoogleDriveMediaClient();var countA=new AtomicInteger();var countB=new AtomicInteger();
        var a=base.withWorkspaceToken(()->{countA.incrementAndGet();throw new Sentinel();});
        var b=base.withWorkspaceToken(()->{countB.incrementAndGet();throw new Sentinel();});
        for(int i=0;i<100;i++){
            try{a.get(ID,null);throw new AssertionError("A fell through");}catch(Sentinel expected){}
            try{b.get(ID,null);throw new AssertionError("B fell through");}catch(Sentinel expected){}
        }
        if(countA.get()!=100||countB.get()!=100)throw new AssertionError("Scoped supplier not preserved");
        for(String token:new String[]{null,""," "}){
            try{base.withWorkspaceToken(()->token).get(ID,null);throw new AssertionError("Blank token accepted");}
            catch(IllegalStateException expected){if(!"Workspace Drive credentials unavailable".equals(expected.getMessage()))throw expected;}
        }
        var service=new WorkspaceGoogleIdentityService(null,new ObjectMapper());
        rejected(service);flag(service,"mediaTest",true);rejected(service);
        flag(service,"enabled",true);flag(service,"publisherEnabled",true);rejected(service);
        flag(service,"publisherEnabled",false);flag(service,"threadsPublisherEnabled",true);rejected(service);
        System.out.println("SCOPED DRIVE GUARDS PASS: 200 isolated supplier calls, 3 missing tokens, 4 disabled/unsafe mode checks; no HTTP");
    }
}
