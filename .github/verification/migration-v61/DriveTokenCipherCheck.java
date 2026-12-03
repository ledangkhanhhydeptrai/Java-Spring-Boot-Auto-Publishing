package com.socialhub.media.drive;
import java.util.*;
public class DriveTokenCipherCheck {
    private static int passed;
    static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);passed++;System.out.println("PASS: "+label);}
    static void reject(Runnable r,String label){try{r.run();}catch(RuntimeException expected){check(true,label);return;}throw new AssertionError(label);}
    public static void main(String[] args){
        var key=Base64.getEncoder().encodeToString(new byte[32]);
        var cipher=new DriveTokenCipher(key);UUID w=UUID.randomUUID(),g=UUID.randomUUID();
        String x=cipher.seal("fixture-refresh-token",w,g,"refresh");
        check("fixture-refresh-token".equals(cipher.open(x,w,g,"refresh")),"AES-GCM round trip");
        check(!x.contains("fixture-refresh-token"),"no plaintext");
        check(!x.equals(cipher.seal("fixture-refresh-token",w,g,"refresh")),"random IV");
        reject(()->cipher.open(x,UUID.randomUUID(),g,"refresh"),"cross-workspace ciphertext rejected");
        reject(()->cipher.open(x,w,UUID.randomUUID(),"refresh"),"old generation ciphertext rejected");
        reject(()->cipher.open(x,w,g,"pkce"),"wrong purpose rejected");
        byte[] tampered=Base64.getDecoder().decode(x.substring(3));tampered[tampered.length-1]^=1;
        reject(()->cipher.open("v1."+Base64.getEncoder().encodeToString(tampered),w,g,"refresh"),"tamper rejected");
        reject(()->new DriveTokenCipher("YWJj"),"short key rejected");
        byte[] different=new byte[32];different[0]=1;
        reject(()->new DriveTokenCipher(Base64.getEncoder().encodeToString(different)).open(x,w,g,"refresh"),"different key rejected");
        System.out.println("CIPHER PASS "+passed+"/9");
    }
}
