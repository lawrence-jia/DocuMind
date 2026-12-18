package com.documind.repository.rerank;

import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import okhttp3.*;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.TimeUnit;

/** WeKnora text rerank protocol: index + relevance_score, preserve original source text. */
@Component
public class ConfiguredReranker {
    private final AiModelProperties properties;
    private final ObjectMapper json;
    private final OkHttpClient http;

    public ConfiguredReranker(
            AiModelProperties properties,
            ObjectMapper json,
            @Qualifier("syncHttpClient") OkHttpClient http) {
        this.properties = properties;
        this.json = json;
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
        // A bounded request: at most 16 source passages of 7500 Unicode characters each.
        for (int offset = 0; offset < documents.size(); offset += 16) {
            var passages =
                    documents.subList(offset, Math.min(documents.size(), offset + 16)).stream()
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
                var request =
                        new Request.Builder()
                                .url(model.getUrl())
                                .post(
                                        RequestBody.create(
                                                json.writeValueAsBytes(payload),
                                                MediaType.get("application/json")));
                if (model.getApiKey() != null && !model.getApiKey().isBlank())
                    request.header("Authorization", "Bearer " + model.getApiKey());
                try (var response = http.newCall(request.build()).execute()) {
                    if (!response.isSuccessful() || response.body() == null)
                        throw new IllegalStateException("Rerank 请求失败");
                    byte[] bytes = response.body().byteStream().readNBytes(1_048_577);
                    if (bytes.length > 1_048_576) throw new IllegalStateException("Rerank 响应过大");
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
                                || index.asInt() >= passages.size()
                                || !seen.add(index.asInt())
                                || !Double.isFinite(score.asDouble()))
                            throw new IllegalStateException("Rerank 返回无效索引或分数");
                        ranked.add(new Rank(offset + index.asInt(), score.asDouble()));
                    }
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Rerank 调用失败", e);
            }
        }
        ranked.sort(
                Comparator.comparingDouble(Rank::score).reversed().thenComparingInt(Rank::index));
        return List.copyOf(ranked);
    }
}
