package com.documind.console.profile;

import com.documind.console.dao.mapper.AvatarAssetMapper;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.spi.ObjectStorageClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Duration;

/** Only registered, old, unreferenced public avatars; never traverses document buckets. */
@Component
public class AvatarCleanupJob {
    private final AvatarAssetMapper assets;
    private final TransactionTemplate transactions;
    private final ObjectStorageClient storage;
    private final String bucket;
    public AvatarCleanupJob(AvatarAssetMapper assets,PlatformTransactionManager manager,ObjectStorageClient storage,RagStorageProperties properties) {
        this.assets=assets;this.transactions=new TransactionTemplate(manager);this.storage=storage;this.bucket=properties.getAssetBucket();
        this.transactions.setTimeout(5);
    }
    @Scheduled(fixedDelayString="${documind.avatar.cleanup-interval-ms:300000}",initialDelay=120000)
    public void clean() {
        long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        for(int i=0;i<50 && System.nanoTime()<deadline;i++) {
            try {
                Boolean removed=transactions.execute(tx -> {
                    String key = assets.lockOldUnreferencedAsset();
                    if (key == null) return false;
                    if(!key.matches("avatars/[0-9]+/[a-f0-9-]{36}\\.png")) return false;
                    storage.deleteAsset(bucket,key,Duration.ofSeconds(2));
                    assets.deleteAsset(key);
                    return true;
                });
                if(!Boolean.TRUE.equals(removed)) break;
            } catch(RuntimeException retryLater) { break; }
        }
    }
}
