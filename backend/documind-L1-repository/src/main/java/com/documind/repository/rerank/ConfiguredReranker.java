package com.documind.repository.rerank;

import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;
import okhttp3.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** WeKnora text rerank protocol: index + relevance_score, preserve original source text. */
@Slf4j
@Component
public class ConfiguredReranker {
    private static final int MAX_RETRIES = 5;
    private static final int MAX_CONCURRENT_REQUESTS = 2;
    private static final int MAX_BATCH_DOCS = 40;
    private static final long BASE_BACKOFF_MS = 450L;
    private static final long MAX_RETRY_AFTER_MS = 8_000L;

    private final AiModelProperties properties;
    private final ObjectMapper json;
    private final OkHttpClient http;
    private final Semaphore inFlight = new Semaphore(MAX_CONCURRENT_REQUESTS, true);
    private final AtomicLong cooldownUntilMs = new AtomicLong(0L);
    private final long baseBackoffMs;

    @Autowired
    public ConfiguredReranker(
            AiModelProperties properties,
            ObjectMapper json,
            @Qualifier("syncHttpClient") OkHttpClient http) {
        this(properties, json, http, BASE_BACKOFF_MS);
    }

    ConfiguredReranker(
            AiModelProperties properties,
            ObjectMapper json,
            OkHttpClient http,
            long baseBackoffMs) {
        this.properties = properties;
        this.json = json;
        this.baseBackoffMs = Math.max(1L, baseBackoffMs);
        this.http =
                http.newBuilder()
                        .readTimeout(60, TimeUnit.SECONDS)
                        .callTimeout(60, TimeUnit.SECONDS)
                        .retryOnConnectionFailure(false)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
    }

    public record Rank(int index, double score) {}

    public List<Rank> rank(String query, List<String> documents) {
        return rank(query, documents, null);
    }

    /** One monotonic deadline across batches, queueing, HTTP and backoff for interactive Agent lookups. */
    public List<Rank> rankForAgent(String query, List<String> documents, long deadlineNanos) {
        return rank(query, documents, deadlineNanos);
    }

    private List<Rank> rank(String query, List<String> documents, Long deadline) {
        String configured = properties.getRerank().getDefaultModel();
        if (configured == null || configured.isBlank() || documents.isEmpty()) return List.of();
        var matches =
                properties.getRerank().getCandidates().stream()
                        .filter(
                                c ->
                                        configured.equals(c.getId())
                                                && Boolean.TRUE.equals(c.getEnabled()))
                        .toList();
        if (matches.size() != 1) throw new IllegalStateException("Rerank 模型不存在、未启用或 ID 重复");
        var model = matches.get(0);
        var ranked = new ArrayList<Rank>();
        // A bounded request: up to 40 passages (matching maxRerankCandidates) to cut RPM by 3x.
        for (int offset = 0; offset < documents.size(); offset += MAX_BATCH_DOCS) {
            var passages =
                    documents.subList(offset, Math.min(documents.size(), offset + MAX_BATCH_DOCS)).stream()
                            .map(
                                    s ->
                                            s.substring(
                                                    0,
                                                    s.offsetByCodePoints(
                                                            0,
                                                            Math.min(
                                                                    7500,
                                                                    s.codePointCount(
                                                                            0, s.length())))))
                            .toList();
            byte[] bytes = executeBatchWithRetry(model, query, passages, deadline);
            parseResults(bytes, offset, passages.size(), ranked);
        }
        ranked.sort(
                Comparator.comparingDouble(Rank::score).reversed().thenComparingInt(Rank::index));
        return List.copyOf(ranked);
    }

    private byte[] executeBatchWithRetry(
            AiModelProperties.ModelCandidate model, String query, List<String> passages, Long deadline) {
        byte[] requestBytes;
        try {
            var payload =
                    Map.of(
                            "model",
                            model.getModel(),
                            "query",
                            query,
                            "documents",
                            passages,
                            "return_documents",
                            model.isReturnDocuments(),
                            "top_n",
                            passages.size());
            requestBytes = json.writeValueAsBytes(payload);
        } catch (IOException e) {
            throw new IllegalStateException("Rerank 请求序列化失败", e);
        }

        int lastStatus = 0;
        IOException lastIo = null;
        int retries = deadline == null ? MAX_RETRIES : 1;
        for (int attempt = 0; attempt <= retries; attempt++) {
            awaitCooldown(deadline);
            boolean acquired = false;
            try {
                if (deadline == null) {
                    inFlight.acquire();
                } else if (!inFlight.tryAcquire(remaining(deadline), TimeUnit.NANOSECONDS)) {
                    throw new IllegalStateException("Rerank 排队超时");
                }
                acquired = true;
                // A peer may have received a 429 while this lookup was queued.
                if (deadline != null && cooldownUntilMs.get() > System.currentTimeMillis()) {
                    throw new IllegalStateException("Rerank 限流冷却");
                }
                var request =
                        new Request.Builder()
                                .url(model.getUrl())
                                .post(
                                        RequestBody.create(
                                                requestBytes, MediaType.get("application/json")));
                if (model.getApiKey() != null && !model.getApiKey().isBlank())
                    request.header("Authorization", "Bearer " + model.getApiKey());
                var call = http.newCall(request.build());
                if (deadline != null) call.timeout().timeout(remaining(deadline), TimeUnit.NANOSECONDS);
                try (var response = call.execute()) {
                    int code = response.code();
                    if (response.isSuccessful() && response.body() != null) {
                        byte[] bytes = response.body().byteStream().readNBytes(1_048_577);
                        if (bytes.length > 1_048_576)
                            throw new IllegalStateException("Rerank 响应过大");
                        return bytes;
                    }
                    lastStatus = code;
                    long waitMs = computeBackoffMs(attempt, response.header("Retry-After"));
                    if (code == 429) {
                        bumpCooldown(waitMs);
                    }
                    if (!isRetryableStatus(code) || attempt == retries || (deadline != null && code == 429)) {
                        throw new IllegalStateException("Rerank 请求失败 (HTTP " + code + ")");
                    }
                    log.debug("Rerank HTTP {}, retry {}/{} after {}ms", code, attempt + 1, retries, waitMs);
                    inFlight.release();
                    acquired = false;
                    sleepInterruptibly(waitMs, deadline);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Rerank 调用被中断");
            } catch (IOException e) {
                lastIo = e;
                if (attempt == retries) {
                    throw new IllegalStateException("Rerank 调用失败", e);
                }
                long waitMs = computeBackoffMs(attempt, null);
                log.debug("Rerank I/O error ({}), retry {}/{} after {}ms",
                        e.getClass().getSimpleName(), attempt + 1, retries, waitMs);
                if (acquired) {
                    inFlight.release();
                    acquired = false;
                }
                sleepInterruptibly(waitMs, deadline);
            } finally {
                if (acquired) inFlight.release();
            }
        }
        throw new IllegalStateException(
                lastIo != null ? "Rerank 调用失败" : "Rerank 请求失败 (HTTP " + lastStatus + ")", lastIo);
    }

    private void parseResults(byte[] bytes, int offset, int batchSize, List<Rank> ranked) {
        try {
            var results = json.readTree(bytes).path("results");
            if (!results.isArray()) throw new IllegalStateException("Rerank 响应缺少 results");
            var seen = new HashSet<Integer>();
            for (var row : results) {
                var index = row.path("index");
                var score =
                        row.has("relevance_score")
                                ? row.path("relevance_score")
                                : row.path("score");
                if (!index.isIntegralNumber()
                        || !score.isNumber()
                        || index.asInt() < 0
                        || index.asInt() >= batchSize
                        || !seen.add(index.asInt())
                        || !Double.isFinite(score.asDouble()))
                    throw new IllegalStateException("Rerank 返回无效索引或分数");
                ranked.add(new Rank(offset + index.asInt(), score.asDouble()));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Rerank 响应解析失败", e);
        }
    }

    private static boolean isRetryableStatus(int code) {
        return code == 429 || code == 502 || code == 503 || code == 504;
    }

    private long computeBackoffMs(int attempt, String retryAfterHeader) {
        if (retryAfterHeader != null && !retryAfterHeader.isBlank()) {
            try {
                long seconds = Long.parseLong(retryAfterHeader.trim());
                if (seconds >= 0) {
                    return Math.min(MAX_RETRY_AFTER_MS, Math.max(baseBackoffMs, seconds * 1000L));
                }
            } catch (NumberFormatException ignored) {
                // Fall back to exponential backoff.
            }
        }
        long exp = baseBackoffMs * (1L << Math.min(attempt, 4));
        long jitter = ThreadLocalRandom.current().nextLong(0, Math.max(1L, baseBackoffMs / 2));
        return Math.min(MAX_RETRY_AFTER_MS, exp + jitter);
    }

    private void bumpCooldown(long waitMs) {
        long target = System.currentTimeMillis() + Math.min(waitMs, 3_000L);
        cooldownUntilMs.accumulateAndGet(target, Math::max);
    }

    private static long remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new IllegalStateException("Rerank 超出检索时间预算");
        return nanos;
    }

    private void awaitCooldown(Long deadline) {
        long delay = cooldownUntilMs.get() - System.currentTimeMillis();
        if (delay > 0) {
            if (deadline != null) throw new IllegalStateException("Rerank 限流冷却");
            sleepInterruptibly(Math.min(delay, 3_000L), null);
        }
    }

    private static void sleepInterruptibly(long ms, Long deadline) {
        if (ms <= 0) return;
        if (deadline != null && remaining(deadline) <= TimeUnit.MILLISECONDS.toNanos(ms)) {
            throw new IllegalStateException("Rerank 重试超出检索时间预算");
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Rerank 重试等待被中断");
        }
    }
}
