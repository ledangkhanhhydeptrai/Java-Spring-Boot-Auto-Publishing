package com.socialhub.media.drive;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import javax.imageio.ImageIO;

final class CompanyThreadsHeifRecoverySmoke {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static byte[] fixture(String name) throws Exception {
        try (var in = CompanyThreadsHeifRecoverySmoke.class.getResourceAsStream("/fixtures/"+name+".b64")) {
            if (in == null) throw new AssertionError("Missing HEIF fixture");
            return Base64.getMimeDecoder().decode(in.readAllBytes());
        }
    }
    static void policy() throws Exception {
        var single=fixture("v11423-single-heic");
        var grid=fixture("v11423-grid-heic");
        require(CompanyThreadsHeifDecoder.supports("image/heic"),"HEIC supported");
        require(CompanyThreadsHeifDecoder.supports("image/heif"),"HEIF supported");
        require(!CompanyThreadsHeifDecoder.supports("image/avif"),"No scope expansion");
        require(DriveImageFormats.valid("image/heic",single),"Single signature");
        require(DriveImageFormats.valid("image/heif",grid),"Grid signature");
        require(CompanyThreadsHeifDecoder.singlePrimaryHevc(single),"Single primary allowed");
        require(!CompanyThreadsHeifDecoder.singlePrimaryHevc(grid),"Grid cannot use tile fallback");
        require(!CompanyThreadsHeifDecoder.singlePrimaryHevc(Arrays.copyOf(single,40)),"Truncated input");
        var sequence=single.clone();
        System.arraycopy(new byte[]{'h','e','v','c'},0,sequence,8,4);
        try {
            CompanyThreadsHeifDecoder.prepare(sequence,"image/heic",1440,7_500_000);
            throw new AssertionError("Sequence accepted");
        } catch(CompanyThreadsImageOptimizer.Rejected expected) {
            require(expected.reason==CompanyThreadsImageOptimizer.Rejection.UNSUPPORTED_INPUT,"Sequence rejection");
        }
        System.out.println("HEIF POLICY PASS");
    }
    static void checkJpeg(byte[] result,int w,int h) throws Exception {
        require("image/jpeg".equals(DriveMediaPlan.jpegOrPngSignature(result)),"JPEG output signature");
        var decoded=ImageIO.read(new ByteArrayInputStream(result));
        require(decoded!=null && decoded.getWidth()==w && decoded.getHeight()==h,"Full image geometry");
    }
    public static void main(String[] args) throws Exception {
        policy();
        if (args.length==0) return;
        byte[] single=fixture("v11423-single-heic");
        byte[] saved=single.clone();
        checkJpeg(CompanyThreadsHeifDecoder.prepare(single,"image/heic",1440,7_500_000),96,64);
        require(Arrays.equals(saved,single),"Original unchanged");
        System.out.println("HEIF NATIVE SINGLE PASS");
        if (args.length>1) {
            Path dir=Files.createTempDirectory("heif-test-");
            try {
                Path input=dir.resolve("original.heic"), output=dir.resolve("decoded.png");
                byte[] grid=fixture("v11423-grid-heic");
                Files.write(input,grid);
                CompanyThreadsHeifDecoder.runLibheif(dir,input,output,Path.of(args[1]),Path.of("/usr/bin/prlimit"));
                var jpeg=CompanyThreadsImageOptimizer.prepareLarge(Files.readAllBytes(output),"image/png",1440,7_500_000);
                checkJpeg(jpeg,192,64);
                require(Arrays.equals(grid,Files.readAllBytes(input)),"Grid original unchanged");
                System.out.println("HEIF NATIVE GRID PASS");
            } finally {
                try(var files=Files.list(dir)){for(var file:files.toList())Files.deleteIfExists(file);}
                Files.deleteIfExists(dir);
            }
        }
    }
}
