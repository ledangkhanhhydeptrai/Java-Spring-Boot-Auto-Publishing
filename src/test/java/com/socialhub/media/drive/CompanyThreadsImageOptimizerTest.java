package com.socialhub.media.drive;

import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThreadsImageOptimizerTest {
    @Test void preservesAspectAndBoundsWithoutUpscaling() throws Exception {
        var image = new BufferedImage(3000,1500,BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image,"png",out);
        image.flush();
        byte[] result = CompanyThreadsImageOptimizer.prepareLarge(out.toByteArray(),"image/png");
        assertTrue(result.length <= 7_500_000);
        var decoded = ImageIO.read(new ByteArrayInputStream(result));
        assertEquals(2048,decoded.getWidth());
        assertEquals(1024,decoded.getHeight());
        decoded.flush();
    }
    @Test void rejectsInvalidInput() {
        assertThrows(IOException.class, () -> CompanyThreadsImageOptimizer.prepareLarge(new byte[]{1,2,3},"image/jpeg"));
    }
}
