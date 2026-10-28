package com.documind.repository.storage;
import com.documind.repository.storage.impl.DefaultFileStorageServiceImpl;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.spi.ObjectStorageClient;
import org.redisson.api.RedissonClient;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class PreparedDocumentUploadTest {
    @Test void uploadUsesTheExactDurableCandidateKeyAndKnowledgeBucket() {
        var storage=mock(ObjectStorageClient.class); var props=new RagStorageProperties();
        var service=new DefaultFileStorageServiceImpl(storage,mock(RedissonClient.class),props);
        var input=new ByteArrayInputStream(new byte[]{1,2,3});
        var result=service.uploadAtKey("space/refresh-exec",input,3,"manual.txt","text/plain");
        assertEquals("space/refresh-exec",result.getUrl()); assertEquals("manual.txt",result.getOriginalFilename());
        assertEquals(3L,result.getSize()); verify(storage).streamPut(props.getKbBucket(),"space/refresh-exec",input,3,"text/plain");
    }
}
