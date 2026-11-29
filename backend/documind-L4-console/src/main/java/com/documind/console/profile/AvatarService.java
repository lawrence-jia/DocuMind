package com.documind.console.profile;

import com.documind.console.dao.mapper.AvatarAssetMapper;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.identity.service.UserService;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.spi.ObjectStorageClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Semaphore;

@Service
@RequiredArgsConstructor
public class AvatarService {
    private final AvatarImageCodec codec;
    private final AvatarAssetMapper assets;
    private final ObjectStorageClient storage;
    private final RagStorageProperties properties;
    private final UserService users;
    private final Semaphore uploads=new Semaphore(2);

    public String upload(MultipartFile file) {
        String userId=UserContext.requireUser().getUserId();
        if(file==null || file.isEmpty() || file.getSize()>AvatarImageCodec.MAX_BYTES) throw new ClientException("头像须为不超过 2 MiB 的 PNG 或 JPEG 图片");
        if(!uploads.tryAcquire()) throw new ClientException("头像上传繁忙，请稍后再试");
        try {
            byte[] png=codec.normalize(file.getBytes(),file.getOriginalFilename());
            String key="avatars/"+userId+"/"+UUID.randomUUID()+".png";
            String url=storage.buildPublicUrl(properties.getAssetBucket(),key);
            if(url==null || url.length()>512) throw new ClientException("头像公开地址配置无效，请联系管理员");
            // Register before external I/O. Failed/abandoned objects remain discoverable for cleanup.
            assets.insertAsset(key,userId,url);
            storage.putAsset(properties.getAssetBucket(),key,png,"image/png",Duration.ofSeconds(15));
            users.replaceAvatar(url,key);
            return url;
        } catch(ClientException e) {throw e;}
        catch(Exception unavailable) {throw new ClientException("头像上传或保存失败，请稍后重试；原头像未被主动清理");}
        finally {uploads.release();}
    }
    public void reset() {UserContext.requireUser();users.replaceAvatar(null,null);}
}
