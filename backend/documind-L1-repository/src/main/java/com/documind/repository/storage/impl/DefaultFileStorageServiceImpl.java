package com.documind.repository.storage.impl;

import cn.hutool.core.lang.Assert;
import cn.hutool.core.lang.UUID;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.dto.StoredFileDTO;
import com.documind.repository.storage.spi.ObjectStorageClient;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import com.documind.foundation.file.FileFormats;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class DefaultFileStorageServiceImpl implements FileStorageService {
    private static final String LOCK_KEY_PREFIX = "documind:kb:space:init:";
    private static final long LOCK_WAIT_SECONDS = 30;

    private final ObjectStorageClient objectStorageClient;
    private final RedissonClient redissonClient;
    private final String kbBucket;
    private final String assetBucket;

    public DefaultFileStorageServiceImpl(ObjectStorageClient objectStorageClient,
                                         RedissonClient redissonClient,
                                         RagStorageProperties properties) {
        this.objectStorageClient = objectStorageClient;
        this.redissonClient = redissonClient;
        this.kbBucket = properties.getKbBucket();
        this.assetBucket = properties.getAssetBucket();
    }

    // ==================== 业务流程: 知识库文档对象存储流式上传 ====================
    @Override
    @SneakyThrows
    public StoredFileDTO upload(String namespace, MultipartFile file) {
        validateNamespace(namespace);
        Assert.isFalse(file == null || file.isEmpty(), "上传文件不能为空");

        String originalFileName = file.getOriginalFilename();
        long size = file.getSize();

        // 1. 使用共享格式目录确认类型；与解析模块无依赖。
        String detectedContentType;
        try (InputStream is = new java.io.BufferedInputStream(file.getInputStream())) {
            detectedContentType = FileFormats.detect(is, originalFileName).mimeType();
        }

        // 2. 组装对象存储相对裸 Key：{collectionName}/{uuid}.{ext}
        // 3. 调用底层 SPI 执行零堆流式上传（streamPut），避免大文件打爆 JVM 内存
        try (InputStream is = file.getInputStream()) {
            String key = documentKey(namespace, originalFileName);
            objectStorageClient.streamPut(kbBucket, key, is, size, detectedContentType);
            return buildStoredFileDTO(key, originalFileName, detectedContentType, size);
        }
    }

    private StoredFileDTO buildStoredFileDTO(String key, String originalFileName, String contentType, long size) {
        return StoredFileDTO.builder()
                .url(key)
                .originalFilename(originalFileName)
                .mimeType(contentType)
                .detectedType(contentType)
                .size(size)
                .build();
    }

    /**
     * 组装知识库文档 key：{@code {namespace}/{uuid}.{ext}}
     */
    private String documentKey(String namespace, String originalFileName) {
        return namespace + "/" + randomKey(originalFileName);
    }

    /**
     * 生成随机对象 key：{@code {32位十六进制}.{ext}}，即去掉连字符的 UUID 加原始后缀
     */
    private String randomKey(String originalFileName) {
        String suffix = extractSuffix(originalFileName);
        String key = UUID.randomUUID().toString().replace("-", "");
        return suffix.isBlank() ? key : key + "." + suffix;
    }

    private String extractSuffix(String originalFileName) {
        if (originalFileName == null) return "";
        int idx = originalFileName.lastIndexOf('.');
        return (idx < 0 || idx == originalFileName.length() - 1) ? "" : originalFileName.substring(idx + 1).trim();
    }

    private void validateNamespace(String namespace) {
        Assert.notBlank(namespace, "namespace 不能为空");
    }

    @Override
    public StoredFileDTO upload(String namespace, InputStream content, long size, String originalFilename, String contentType) {
        validateNamespace(namespace);
        return uploadAtKey(documentKey(namespace, originalFilename), content, size, originalFilename, contentType);
    }

    @Override
    public StoredFileDTO uploadAtKey(String key, InputStream content, long size, String originalFilename, String contentType) {
        Assert.notBlank(key, "对象键不能为空");
        Assert.notNull(content, "上传内容不能为空");
        Assert.isTrue(size >= 0, "上传内容大小不能小于 0");
        String detected = resolveContentType(originalFilename, contentType);
        objectStorageClient.streamPut(kbBucket, key, content, size, detected);
        return buildStoredFileDTO(key, originalFilename, detected, size);
    }

    private String resolveContentType(String originalFilename, String contentType) {
        if (contentType != null && !contentType.isBlank()) return contentType;
        if (originalFilename != null && !originalFilename.isBlank()) return FileFormats.mime(FileFormats.extension(originalFilename));
        return null;
    }

    @Override
    @SneakyThrows
    public StoredFileDTO upload(String namespace, byte[] content, String originalFilename, String contentType) {
        Assert.notNull(content, "上传内容不能为空");
        String detected = resolveContentType(originalFilename, contentType);
        String key = randomKey(originalFilename);
        objectStorageClient.streamPut(assetBucket, key, new ByteArrayInputStream(content), content.length, detected);
        return buildStoredFileDTO(key, originalFilename, detected, content.length);
    }

    @Override
    @SneakyThrows
    public StoredFileDTO reliableUpload(String namespace, InputStream content, long size, String originalFilename, String contentType) {
        validateNamespace(namespace);
        Assert.notNull(content, "上传内容不能为空");
        Assert.isTrue(size >= 0, "上传内容大小不能小于 0");
        String detected = resolveContentType(originalFilename, contentType);
        String key = documentKey(namespace, originalFilename);
        objectStorageClient.reliablePut(kbBucket, key, content, size, detected);
        return buildStoredFileDTO(key, originalFilename, detected, size);
    }

    @Override
    @SneakyThrows
    public StoredFileDTO uploadAsset(byte[] content, String originalFilename, String contentType) {
        Assert.notNull(content, "上传内容不能为空");
        String detected = resolveContentType(originalFilename, contentType);
        String key = randomKey(originalFilename);
        objectStorageClient.streamPut(assetBucket, key, new ByteArrayInputStream(content), content.length, detected);
        return buildStoredFileDTO(key, originalFilename, detected, content.length);
    }

    @Override
    public InputStream openStream(String key) {
        Assert.notBlank(key, "对象 key 不能为空");
        return objectStorageClient.getObject(kbBucket, key);
    }

    @Override
    public void deleteByUrl(String key) {
        Assert.notBlank(key, "对象 key 不能为空");
        objectStorageClient.deleteObject(kbBucket, key);
    }

    @Override
    public String getPublicUrl(String key) {
        Assert.notBlank(key, "对象 key 不能为空");
        return objectStorageClient.buildPublicUrl(assetBucket, key);
    }

    @Override
    public void createKnowledgeSpace(String namespace) {
        validateNamespace(namespace);
        String markerKey = namespace + "/";
        if(objectStorageClient.objectExists(kbBucket, markerKey)) {
            return;
        }

        // 集群下使用分布式锁 + 双重检查保证目录只建一次，替代旧 createBucket 的冲突
        RLock lock = redissonClient.getLock(LOCK_KEY_PREFIX + namespace);
        boolean locked;
        try{
            locked = lock.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
        }catch (InterruptedException e){
            // 将中断标志位设置为 true 以便上层的线程池或运行框架在后续能够正确处理线程生命周期（例如响应 JVM 停机信号、取消任务等）。
            Thread.currentThread().interrupt();
            throw new ServiceException("知识库目录初始化获取分布式锁被中断 namespace=" + namespace);
        }
        if(!locked){
            throw new ServiceException("知识库目录初始化获取分布式锁超时 namespace=" + namespace);
        }

        try{
            // 第二次检查：放置在排队等锁的时候，前一个进程已经创建成功了
            if(objectStorageClient.objectExists(kbBucket, markerKey)){
                return;
            }
            //写入一个 0 字节标记对象，使得空知识库目录在控制台可见
            objectStorageClient.streamPut(kbBucket, markerKey, new ByteArrayInputStream(new byte[0]), 0, null);
            log.info("知识库目录创建成功 bucket={}, namespace={}", kbBucket, namespace);
        } finally {
            if(lock.isHeldByCurrentThread()){
                lock.unlock();
            }
        }
    }

    @Override
    public void deleteKnowledgeSpace(String namespace) {
        validateNamespace(namespace);
        objectStorageClient.deleteByPrefix(kbBucket, namespace + "/");
    }
}
