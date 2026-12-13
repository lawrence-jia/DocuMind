package com.documind.repository.embedding.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.batch.DynamicMicroBatcher;

import java.util.List;
import java.util.function.BiFunction;

/**
 * Load-adaptive dynamic micro-batcher for online query embeddings, scoped by security isolation
 * domain and {@code modelId}, backed by {@link DynamicMicroBatcher}.
 */
final class DynamicEmbeddingBatcher implements AutoCloseable {
    private static final long REQUEST_TIMEOUT_SECONDS = 60L;

    record EmbeddingKey(String isolationDomain, String modelId) {}

    private final DynamicMicroBatcher<EmbeddingKey, String, List<Float>> delegate;

    DynamicEmbeddingBatcher(
            BiFunction<List<String>, String, List<List<Float>>> executor,
            int minBatchSize,
            int maxBatchSize,
            int maxChars,
            long minWaitMs,
            long maxWaitMs,
            int maxConcurrent,
            int queueCapacity) {
        this(executor, minBatchSize, maxBatchSize, maxChars, minWaitMs, maxWaitMs,
                maxConcurrent, queueCapacity, REQUEST_TIMEOUT_SECONDS);
    }

    DynamicEmbeddingBatcher(
            BiFunction<List<String>, String, List<List<Float>>> executor,
            int minBatchSize,
            int maxBatchSize,
            int maxChars,
            long minWaitMs,
            long maxWaitMs,
            int maxConcurrent,
            int queueCapacity,
            long timeoutSeconds) {
        int safeMaxChars = Math.max(1, maxChars);
        this.delegate =
                new DynamicMicroBatcher<>(
                        (texts, key) -> executor.apply(texts, key == null || key.modelId().isEmpty() ? null : key.modelId()),
                        text -> text.codePointCount(0, text.length()),
                        text -> {
                            if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > safeMaxChars) {
                                throw new ClientException("Embedding 单块为空或超过单批字符上限，请调整分块大小");
                            }
                        },
                        minBatchSize,
                        maxBatchSize,
                        safeMaxChars,
                        minWaitMs,
                        maxWaitMs,
                        maxConcurrent,
                        queueCapacity,
                        "embedding-batch",
                        timeoutSeconds);
    }

    List<Float> submit(String isolationDomain, String text, String modelId) {
        return delegate.submit(new EmbeddingKey(isolationDomain, modelId == null ? "" : modelId), text);
    }

    List<List<Float>> submitBatch(String isolationDomain, List<String> texts, String modelId) {
        return delegate.submitBatch(new EmbeddingKey(isolationDomain, modelId == null ? "" : modelId), texts);
    }

    List<Float> submit(String text, String modelId) {
        return submit("shared", text, modelId);
    }

    List<List<Float>> submitBatch(List<String> texts, String modelId) {
        return submitBatch("shared", texts, modelId);
    }

    int targetBatchSize(int queued) {
        return delegate.targetBatchSize(queued);
    }

    long targetWaitMs(int queued) {
        return delegate.targetWaitMs(queued);
    }

    int activeQueueCount() {
        return delegate.activeQueueCount();
    }

    @Override
    public void close() {
        delegate.close();
    }
}
