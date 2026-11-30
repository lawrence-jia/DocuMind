package com.documind.repository.resource;

import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.storage.config.RagStorageProperties;
import com.documind.repository.storage.spi.ObjectStorageClient;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Stable identities and ownership claims; physical storage never becomes persisted rich text. */
@Service
public class ResourceCatalog {
    public static final String SCHEME = "resource://";
    public static final Pattern REFERENCE =
            Pattern.compile("resource://([A-Za-z0-9_-]{22})(?![A-Za-z0-9_-])");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ResourceMapper mapper;
    private final ObjectStorageClient objects;
    private final RagStorageProperties storage;
    private final ResourceProperties properties;
    private final TransactionTemplate transactions;

    public ResourceCatalog(
            ResourceMapper mapper,
            ObjectStorageClient objects,
            RagStorageProperties storage,
            ResourceProperties properties,
            PlatformTransactionManager tx) {
        this.mapper = mapper;
        this.objects = objects;
        this.storage = storage;
        this.properties = properties;
        transactions = new TransactionTemplate(tx);
    }

    public static String handle(String reference) {
        if (reference == null || !reference.matches("resource://[A-Za-z0-9_-]{22}"))
            throw new ClientException("资源引用无效");
        return reference.substring(SCHEME.length());
    }

    public static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String token(int bytes) {
        byte[] random = new byte[bytes];
        RANDOM.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    public StoredResource storeBytes(
            String scope,
            byte[] data,
            String name,
            String mime,
            String category,
            boolean deduplicate) {
        return store(
                scope,
                data.length,
                hash(data),
                name,
                mime,
                category,
                deduplicate,
                () -> new ByteArrayInputStream(data));
    }

    /** Source streams can be reopened for retries; the hash was computed over the original file. */
    public StoredResource store(
            String scope,
            long size,
            String hash,
            String name,
            String mime,
            String category,
            boolean deduplicate,
            Supplier<InputStream> source) {
        var resource = new StoredResource();
        resource.setHandle(token(16));
        resource.setScopeId(scope);
        resource.setProvider(storage.getType());
        resource.setBucket(storage.getResourceBucket());
        String filename = name == null ? "file" : name.replace('\\', '/');
        filename = filename.substring(filename.lastIndexOf('/') + 1);
        resource.setOriginalName(filename.substring(0, Math.min(filename.length(), 512)));
        resource.setMimeType(mime);
        resource.setSize(size);
        resource.setContentHash(hash);
        resource.setDedupKey(deduplicate ? hash : null);
        resource.setState("staging");
        String ext = com.documind.foundation.file.FileFormats.extension(filename);
        if (!ext.matches("[a-z0-9]{1,12}")) ext = "bin";
        resource.setObjectKey(category + "/" + resource.getHandle() + "." + ext);
        resource.setOrphanAfter(
                new Date(
                        System.currentTimeMillis()
                                + Math.max(1, properties.getOrphanGraceMinutes()) * 60_000L));
        if (mapper.stage(resource) == 0) {
            resource = mapper.reusable(scope, hash);
            if (resource == null) throw new ServiceException("资源目录暂不可用，请重试");
        }
        if ("active".equals(resource.getState())) return resource;
        // A concurrent writer of the same content may safely write identical bytes to the same key.
        try (var input = source.get()) {
            objects.streamPut(resource.getBucket(), resource.getObjectKey(), input, size, mime);
        } catch (Exception e) {
            throw new ServiceException("资源文件上传失败，临时记录将自动回收");
        }
        if (mapper.activate(resource.getHandle()) != 1)
            throw new ServiceException("资源已进入回收状态，请重新上传");
        resource.setState("active");
        return resource;
    }

    public StoredResource require(String reference) {
        var resource = mapper.find(handle(reference));
        if (resource == null || !"active".equals(resource.getState()))
            throw new ClientException("资源不存在或已过期");
        return resource;
    }

    public void bind(
            String reference,
            String ownerType,
            String ownerId,
            String relation,
            String claim,
            Date expires) {
        transactions.executeWithoutResult(
                tx -> {
                    String handle = handle(reference);
                    var resource = mapper.lock(handle);
                    if (resource == null || !"active".equals(resource.getState()))
                        throw new ClientException("资源已失效，未建立绑定");
                    mapper.bind(
                            new ResourceMapper.Binding(
                                    handle,
                                    ownerType,
                                    ownerId,
                                    relation,
                                    claim == null ? "" : claim,
                                    expires));
                });
    }

    public void release(String type, String id) {
        mapper.release(type, id);
    }

    public void releaseClaim(String type, String id, String claim) {
        mapper.releaseClaim(type, id, claim);
    }

    public List<ResourceMapper.Binding> bindings(String reference) {
        return mapper.bindings(handle(reference));
    }

    /** Caller must check a business owner claim before opening an object. */
    public InputStream open(StoredResource resource) {
        return objects.getObject(resource.getBucket(), resource.getObjectKey());
    }

    public byte[] bytes(String reference, long maximum) {
        var resource = require(reference);
        if (resource.getSize() > maximum) throw new ClientException("资源超过读取预算");
        try (var input = open(resource)) {
            byte[] bytes = input.readNBytes(Math.toIntExact(maximum + 1));
            if (bytes.length > maximum) throw new IOException();
            return bytes;
        } catch (IOException e) {
            throw new ServiceException("读取资源文件失败");
        }
    }

    public String dataUri(String reference) {
        var resource = require(reference);
        if (!Set.of("image/png", "image/jpeg", "image/webp", "image/gif")
                .contains(resource.getMimeType())) throw new ClientException("图片格式不能直接发送给视觉模型");
        return "data:"
                + resource.getMimeType()
                + ";base64,"
                + Base64.getEncoder().encodeToString(bytes(reference, 10 * 1024 * 1024L));
    }

    public record AccessGrant(String token, String reference, Date expiresAt) {}

    /** Authorization is performed by the boundary layer before calling this method. */
    public AccessGrant grant(String reference, String userId) {
        var resource = require(reference);
        String token = token(32);
        var expires =
                new Date(
                        System.currentTimeMillis()
                                + Math.max(1, Math.min(600, properties.getGrantSeconds())) * 1000L);
        mapper.grant(
                hash(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                resource.getHandle(),
                userId,
                expires);
        return new AccessGrant(token, reference, expires);
    }

    public ResourceMapper.Grant grant(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}"))
            throw new ClientException("访问链接无效或已过期");
        var grant = mapper.findGrant(hash(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        if (grant == null) throw new ClientException("访问链接无效或已过期");
        return grant;
    }

    public void revoke(String token, String userId) {
        mapper.revoke(hash(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)), userId);
    }

    public String presigned(String reference) {
        var resource = require(reference);
        return objects.presignGet(
                resource.getBucket(),
                resource.getObjectKey(),
                Duration.ofSeconds(Math.max(1, Math.min(600, properties.getGrantSeconds()))));
    }

    public int cleanup() {
        int count = 0;
        for (String handle : mapper.cleanupCandidates()) {
            var resource =
                    transactions.execute(
                            tx -> {
                                var row = mapper.lock(handle);
                                if (row == null
                                        || "deleted".equals(row.getState())
                                        || row.getOrphanAfter().after(new Date())
                                        || mapper.activeClaims(handle) > 0) return null;
                                mapper.deleting(handle);
                                return row;
                            });
            if (resource == null) continue;
            try {
                objects.deleteObject(resource.getBucket(), resource.getObjectKey());
                mapper.deleted(handle);
                count++;
            } catch (RuntimeException failed) {
                /* The deleting row remains durable for the next cleanup attempt. */
            }
        }
        mapper.cleanGrants();
        return count;
    }
}
