package com.documind.console.profile;

import com.documind.foundation.exceptions.ClientException;
import org.springframework.stereotype.Component;
import javax.imageio.ImageIO;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Locale;

@Component
public class AvatarImageCodec {
    public static final int MAX_BYTES=2*1024*1024;
    public byte[] normalize(byte[] source,String filename) {
        if(source==null || source.length==0 || source.length>MAX_BYTES) throw new ClientException("头像须为不超过 2 MiB 的 PNG 或 JPEG 图片");
        String name=filename==null?"":filename.toLowerCase(Locale.ROOT);
        try(var input=ImageIO.createImageInputStream(new ByteArrayInputStream(source))) {
            var readers=ImageIO.getImageReaders(input);
            if(!readers.hasNext()) throw new ClientException("无法读取头像图片，请使用 PNG 或 JPEG");
            var reader=readers.next();
            try {
                reader.setInput(input,true,true);
                String format=reader.getFormatName().toLowerCase(Locale.ROOT);
                if(!((format.equals("png")&&name.endsWith(".png")) || (format.equals("jpeg")&&(name.endsWith(".jpg")||name.endsWith(".jpeg")))))
                    throw new ClientException("头像内容与扩展名须匹配，只支持 PNG/JPG/JPEG");
                int width=reader.getWidth(0),height=reader.getHeight(0);
                if(width<1||height<1||width>4096||height>4096||(long)width*height>12_000_000) throw new ClientException("头像尺寸过大，最大 4096×4096 且不超过 1200 万像素");
                BufferedImage original=reader.read(0);
                double scale=Math.min(1.0,512.0/Math.max(width,height));
                var result=new BufferedImage(Math.max(1,(int)(width*scale)),Math.max(1,(int)(height*scale)),BufferedImage.TYPE_INT_ARGB);
                var graphics=result.createGraphics();
                try { graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);graphics.drawImage(original,0,0,result.getWidth(),result.getHeight(),null); }
                finally { graphics.dispose();original.flush(); }
                var output=new ByteArrayOutputStream();ImageIO.write(result,"png",output);result.flush();
                if(output.size()>MAX_BYTES) throw new ClientException("头像编码后过大，请选择更小的图片");
                return output.toByteArray();
            } finally { reader.dispose(); }
        } catch(ClientException e) {throw e;}
        catch(Exception invalid) {throw new ClientException("头像格式损坏，请重新选择 PNG 或 JPEG 图片");}
    }
}
