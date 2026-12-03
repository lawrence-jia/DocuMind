package com.documind.repository.embedding.impl;

import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import java.util.List;

/** 与知识库管理共用模型解析，不静默回退显式指定的无效模型。 */
@Service
@Primary
public class RoutingEmbeddingService implements EmbeddingService {
    private final EmbeddingModelRegistry models;
    private final AiModelProperties properties;
    private final Semaphore modelSlots;

    public RoutingEmbeddingService(EmbeddingModelRegistry models, AiModelProperties properties) {
        this.models = models; this.properties = properties;
        if (properties.getEmbeddingMaxConcurrent() < 1) throw new ClientException("Embedding 并发上限必须大于 0");
        this.modelSlots = new Semaphore(properties.getEmbeddingMaxConcurrent());
    }
    @Override
    public String modelSignature(String modelId) {
        return models.configuredSignature(modelId);
    }

    @Override
    public List<Float> embed(String text, String modelId) {
        return embedBatch(java.util.Collections.singletonList(text), modelId).get(0);
    }
    @Override
    public List<List<Float>> embedBatch(List<String> texts, String modelId) {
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
            boolean acquired = false;
            try {
                acquired = modelSlots.tryAcquire(45, TimeUnit.SECONDS);
                if (!acquired) throw new ServiceException("Embedding 服务繁忙，本次任务结束");
                batch = resolved.client().embedBatch(texts.subList(start, end), resolved.candidate());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); throw new ServiceException("Embedding 请求已取消");
            } finally { if (acquired) modelSlots.release(); }
            if (batch == null || batch.size() != end - start) throw new ServiceException("Embedding 返回条数与批次不符");
            result.addAll(batch); start = end;
        }
        return result;
    }
}
