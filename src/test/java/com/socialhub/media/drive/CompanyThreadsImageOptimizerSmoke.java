package com.socialhub.media.drive;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Random;
import javax.imageio.ImageIO;
public final class CompanyThreadsImageOptimizerSmoke {
    public static void main(String[] args) throws Exception {
        var image=new BufferedImage(2200,1600,BufferedImage.TYPE_INT_RGB);
        var random=new Random(42);
        for(int y=0;y<1600;y++) for(int x=0;x<2200;x++) image.setRGB(x,y,random.nextInt());
        var out=new ByteArrayOutputStream(); ImageIO.write(image,"png",out);
        byte[] input=out.toByteArray();
        if(input.length<=8_000_000) throw new AssertionError("fixture too small");
        byte[] result=CompanyThreadsImageOptimizer.optimize(input,"image/png");
        var decoded=ImageIO.read(new ByteArrayInputStream(result));
        if(result.length>7_500_000 || decoded.getWidth()!=2200 || decoded.getHeight()!=1600) throw new AssertionError();
        System.out.println("OPTIMIZER PASS: "+input.length+" -> "+result.length);
    }
}
