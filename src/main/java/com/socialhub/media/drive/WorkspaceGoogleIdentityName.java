package com.socialhub.media.drive;

import java.util.UUID;
import java.nio.ByteBuffer;
import java.math.BigInteger;

/** All 128 UUID bits, not a truncated hash. GCP account ID is 29 characters. */
public final class WorkspaceGoogleIdentityName {
    private WorkspaceGoogleIdentityName() {}
    public static String accountId(UUID workspace) {
        byte[] bytes=ByteBuffer.allocate(16).putLong(workspace.getMostSignificantBits()).putLong(workspace.getLeastSignificantBits()).array();
        String value=new BigInteger(1,bytes).toString(32);
        return "ws-"+"0".repeat(26-value.length())+value;
    }
    public static String email(UUID workspace,String project) {
        if(project==null||!project.matches("[a-z][a-z0-9-]{4,28}[a-z0-9]"))throw new IllegalArgumentException("Invalid dedicated identity project");
        return accountId(workspace)+"@"+project+".iam.gserviceaccount.com";
    }
}
