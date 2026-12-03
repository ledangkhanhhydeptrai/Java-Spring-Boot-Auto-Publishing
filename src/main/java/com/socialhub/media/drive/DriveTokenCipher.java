package com.socialhub.media.drive;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/** Versioned authenticated encryption. Bind ciphertext to workspace, generation and purpose. */
public final class DriveTokenCipher {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final SecretKeySpec key;
    public DriveTokenCipher(String base64Key) {
        byte[] raw=Base64.getDecoder().decode(base64Key);
        if(raw.length!=32) throw new IllegalArgumentException("Drive OAuth key must be 32 bytes");
        key=new SecretKeySpec(raw,"AES");
        java.util.Arrays.fill(raw,(byte)0);
    }
    private byte[] aad(UUID workspace,UUID generation,String purpose) {
        return ("socialhub-drive-v1|"+workspace+"|"+generation+"|"+purpose).getBytes(StandardCharsets.UTF_8);
    }
    public String seal(String text,UUID workspace,UUID generation,String purpose) {
        try {
            byte[] iv=new byte[12]; RANDOM.nextBytes(iv);
            Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE,key,new GCMParameterSpec(128,iv));
            c.updateAAD(aad(workspace,generation,purpose));
            byte[] encrypted=c.doFinal(text.getBytes(StandardCharsets.UTF_8));
            byte[] combined=new byte[iv.length+encrypted.length];
            System.arraycopy(iv,0,combined,0,iv.length);
            System.arraycopy(encrypted,0,combined,iv.length,encrypted.length);
            return "v1."+Base64.getEncoder().encodeToString(combined);
        } catch(Exception e){throw new IllegalStateException("Drive OAuth encryption failed");}
    }
    public String open(String encoded,UUID workspace,UUID generation,String purpose) {
        try {
            if(encoded==null||!encoded.startsWith("v1.")||encoded.length()>65536) throw new IllegalArgumentException();
            byte[] bytes=Base64.getDecoder().decode(encoded.substring(3));
            if(bytes.length<29) throw new IllegalArgumentException();
            Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,bytes,0,12));
            c.updateAAD(aad(workspace,generation,purpose));
            return new String(c.doFinal(bytes,12,bytes.length-12),StandardCharsets.UTF_8);
        } catch(Exception e){throw new IllegalStateException("Drive OAuth credential cannot be decrypted");}
    }
}
