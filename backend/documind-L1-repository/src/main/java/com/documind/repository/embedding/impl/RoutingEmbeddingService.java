package com.documind.repository.embedding.impl;

import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.rerank.ResourceLimiter;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import java.util.List;

/** 与知识库管理共用模型解析，不静默回退显式指定的无效模型。 */
@Service
@Primary
public class RoutingEmbeddingService implements EmbeddingService, AutoCloseable {
    private final EmbeddingModelRegistry models;
    private final AiModelProperties properties;
    private final Semaphore modelSlots;
    private final ResourceLimiter limits;
    private final DynamicEmbeddingBatcher batcher;

    public RoutingEmbeddingService(EmbeddingModelRegistry models, AiModelProperties properties) {
        this(models, properties, (ResourceLimiter) null);
    }

    @Autowired
    public RoutingEmbeddingService(
            EmbeddingModelRegistry models,
            AiModelProperties properties,
            ObjectProvider<ResourceLimiter> limitsProvider) {
        this(models, properties, limitsProvider == null ? null : limitsProvider.getIfAvailable());
    }

    public RoutingEmbeddingService(
            EmbeddingModelRegistry models,
            AiModelProperties properties,
            ResourceLimiter limits) {
        this.models = models;
        this.properties = properties;
        this.limits = limits;
        if (properties.getEmbeddingMaxConcurrent() < 1) throw new ClientException("Embedding 并发上限必须大于 0");
        this.modelSlots = new Semaphore(properties.getEmbeddingMaxConcurrent());
        this.batcher = properties.isEmbeddingDynamicBatchEnabled()
                ? new DynamicEmbeddingBatcher(
                        this::executeEmbedBatch,
                        properties.getEmbeddingDynamicBatchMinSize(),
                        properties.getEmbeddingDynamicBatchMaxSize(),
                        Math.max(1, properties.getEmbeddingBatchMaxChars()),
                        properties.getEmbeddingDynamicBatchMinWaitMs(),
                        properties.getEmbeddingDynamicBatchMaxWaitMs(),
                        properties.getEmbeddingMaxConcurrent(),
                        properties.getEmbeddingDynamicBatchQueueCapacity())
                : null;
    }

    @Override
    @PreDestroy
    public void close() {
        if (batcher != null) batcher.close();
    }

    private String resolveIsolationDomain() {
        if ("SHARED".equalsIgnoreCase(properties.getEmbeddingBatchIsolationMode())) {
            return "shared";
        }
        String userId = UserContext.getUserId();
        return userId == null || userId.isBlank() ? null : "user:" + userId;
    }

    @Override
    public String modelSignature(String modelId) {
        return models.configuredSignature(modelId);
    }

    @Override
    public List<Float> embed(String text, String modelId) {
        String domain = batcher == null ? null : resolveIsolationDomain();
        if (domain != null) {
            return batcher.submit(domain, text, modelId);
        }
        return executeEmbedBatch(java.util.Collections.singletonList(text), modelId).get(0);
    }

    @Override
    public List<List<Float>> embedQueries(List<String> texts, String modelId) {
        if (texts == null || texts.isEmpty()) return List.of();
        String domain = batcher == null ? null : resolveIsolationDomain();
        if (domain != null) {
            return batcher.submitBatch(domain, texts, modelId);
        }
        return executeEmbedBatch(texts, modelId);
    }

    @Override
    public List<List<Float>> embedBatch(List<String> texts, String modelId) {
        return executeEmbedBatch(texts, modelId);
    }

    private List<List<Float>> executeEmbedBatch(List<String> texts, String modelId) {
        var resolved = models.resolve(modelId);
        if (texts == null || texts.isEmpty()) return List.of();
        int maxCount = properties.getEmbeddingBatchSize(), maxChars = properties.getEmbeddingBatchMaxChars();
        if (maxCount < 1 || maxChars < 1) throw new ClientException("Embedding 批量限制必须大于 0");
        // 先检查所有单块长度，避免前几批计算成功后才发现某一块无法请求。
        for (String text : texts) {
            if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > maxChars)
                throw new ClientException("Embedding 单块为空或超过单批字符上限，请调整分块大小");
        }
        var result = new java.util.ArrayList<List<Float>>(texts.size());
        for (int start = 0; start < texts.size();) {
            int end = start, chars = 0;
            while (end < texts.size() && end - start < maxCount) {
                String text = texts.get(end);
                int length = text.codePointCount(0, text.length());
                if (length > maxChars - chars) break;
                chars += length; end++;
            }
            List<List<Float>> batch;
            List<String> slice = texts.subList(start, end);
            boolean acquired = false;
            try {
                acquired = modelSlots.tryAcquire(45, TimeUnit.SECONDS);
                if (!acquired) throw new ServiceException("Embedding 服务繁忙，本次任务结束");
                batch = limits != null && limits.embedding != null
                        ? limits.embedding.call(() -> resolved.client().embedBatch(slice, resolved.candidate()))
                        : resolved.client().embedBatch(slice, resolved.candidate());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); throw new ServiceException("Embedding 请求已取消");
            } finally { if (acquired) modelSlots.release(); }
            if (batch == null || batch.size() != end - start) throw new ServiceException("Embedding 返回条数与批次不符");
            result.addAll(batch); start = end;
        }
        return result;
    }
}
