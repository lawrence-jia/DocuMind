package com.documind.console.profile;

import com.documind.foundation.exceptions.ClientException;
import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import static org.junit.jupiter.api.Assertions.*;

class AvatarImageCodecTest {
    private byte[] image(int width,int height,String format) throws Exception {
        var source=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);var out=new ByteArrayOutputStream();ImageIO.write(source,format,out);return out.toByteArray();
    }
    @Test void pngIsResizedAndReencoded() throws Exception {
        byte[] result=new AvatarImageCodec().normalize(image(1024,200,"png"),"avatar.png");
        var decoded=ImageIO.read(new ByteArrayInputStream(result));assertEquals(512,decoded.getWidth());assertEquals(100,decoded.getHeight());
    }
    @Test void jpegBecomesControlledPng() throws Exception {
        byte[] result=new AvatarImageCodec().normalize(image(60,40,"jpeg"),"avatar.jpg");
        assertEquals((byte)0x89,result[0]);assertNotNull(ImageIO.read(new ByteArrayInputStream(result)));
    }
    @Test void fakeExtensionAndSvgAreRejected() throws Exception {
        assertThrows(ClientException.class,()->new AvatarImageCodec().normalize("<svg/>".getBytes(),"avatar.png"));
        byte[] jpeg=image(2,2,"jpeg");assertThrows(ClientException.class,()->new AvatarImageCodec().normalize(jpeg,"avatar.png"));
    }
    @Test void sizeAndPixelBoundsAreAppliedBeforeFullDecode() throws Exception {
        assertThrows(ClientException.class,()->new AvatarImageCodec().normalize(new byte[AvatarImageCodec.MAX_BYTES+1],"avatar.png"));
        byte[] wide=image(5000,1,"png");assertThrows(ClientException.class,()->new AvatarImageCodec().normalize(wide,"avatar.png"));
    }
}
