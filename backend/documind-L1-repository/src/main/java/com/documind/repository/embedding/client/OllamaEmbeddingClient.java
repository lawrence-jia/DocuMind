package com.documind.repository.embedding.client;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.embedding.EmbeddingClient;
import com.documind.repository.embedding.config.AiModelProperties;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Ollama 文本向量嵌入客户端（严格对齐 Ragent OllamaEmbeddingClient）
 * 对接 Ollama 的 /v1/embeddings 或 /api/embeddings 接口
 */
@Slf4j
@Component
public class OllamaEmbeddingClient implements EmbeddingClient {

    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient httpClient;

    public OllamaEmbeddingClient(@Qualifier("syncHttpClient") OkHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public String provider() {
        return "ollama";
    }

    @Override
    public List<Float> embed(String text, AiModelProperties.ModelCandidate candidate) {
        List<List<Float>> results = embedBatch(List.of(text), candidate);
        return results.isEmpty() ? Collections.emptyList() : results.get(0);
    }

    @Override
    public List<List<Float>> embedBatch(List<String> texts, AiModelProperties.ModelCandidate candidate) {
        if (texts == null || texts.isEmpty()) {
            return Collections.emptyList();
        }

        String baseUrl = candidate.getUrl() != null ? candidate.getUrl().replaceAll("/+$", "") : "http://localhost:11434";
        String requestUrl = baseUrl + "/v1/embeddings";

        JsonObject body = new JsonObject();
        body.addProperty("model", candidate.getModel());
        JsonArray inputArray = new JsonArray();
        for (String text : texts) {
            inputArray.add(text);
        }
        body.add("input", inputArray);

        RequestBody requestBody = RequestBody.create(body.toString(), JSON_MEDIA_TYPE);
        Request request = new Request.Builder()
                .url(requestUrl)
                .post(requestBody)
                .build();

        long startTime = System.currentTimeMillis();
        try (Response response = httpClient.newCall(request).execute()) {
            long duration = System.currentTimeMillis() - startTime;
            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "";
                log.error("Ollama embedding 请求失败 - 模型: {}, 条数: {}, 耗时: {}ms, code: {}, body: {}",
                        candidate.getModel(), texts.size(), duration, response.code(), errorBody);
                throw new ServiceException("Ollama 向量化请求失败: HTTP " + response.code());
            }

            String respBody = response.body() != null ? response.body().string() : "";
            JsonObject json = JsonParser.parseString(respBody).getAsJsonObject();

            if (json.has("error")) {
                throw new ServiceException("Ollama 返回错误: " + json.get("error").toString());
            }

            JsonArray data = json.getAsJsonArray("data");
            if (data == null || data.isEmpty()) {
                throw new ServiceException("Ollama 响应中缺少 data 向量数组");
            }

            List<List<Float>> results = new ArrayList<>(data.size());
            int targetDim = candidate.getDimension() != null ? candidate.getDimension() : 1536;
            for (JsonElement el : data) {
                JsonObject obj = el.getAsJsonObject();
                JsonArray emb = obj.getAsJsonArray("embedding");
                if (emb == null) {
                    throw new ServiceException("Ollama 响应中缺少 embedding 字段");
                }
                List<Float> vector = new ArrayList<>(Math.max(emb.size(), targetDim));
                for (JsonElement v : emb) {
                    vector.add(v.getAsFloat());
                }
                // 维度对齐保护：若底层模型原生输出 768 维，而数据库物理要求 1536 维，自动补零对齐
                if (vector.size() < targetDim) {
                    while (vector.size() < targetDim) {
                        vector.add(0.0f);
                    }
                }
                results.add(vector);
            }

            log.info("Ollama embedding 成功 - 模型: {}, 批次大小: {}, 输出维度: {}, 耗时: {}ms",
                    candidate.getModel(), texts.size(), targetDim, duration);
            return results;
        } catch (IOException e) {
            log.error("Ollama embedding 连接异常 - url: {}, 原因: {}", requestUrl, e.getMessage());
            throw new ServiceException("连接 Ollama embedding 服务失败: " + e.getMessage());
        }
    }
}
