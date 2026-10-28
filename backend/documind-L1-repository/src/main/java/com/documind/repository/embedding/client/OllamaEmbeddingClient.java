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
        this.httpClient = httpClient.newBuilder().retryOnConnectionFailure(false).build();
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
                log.error("Ollama embedding 请求失败 - 模型: {}, 条数: {}, 耗时: {}ms, code: {}",
                        candidate.getModel(), texts.size(), duration, response.code());
                throw new ServiceException("Ollama 向量化请求失败: HTTP " + response.code());
            }

            String respBody = response.body() != null ? response.body().string() : "";
            JsonObject json = JsonParser.parseString(respBody).getAsJsonObject();

            if (json.has("error")) {
                throw new ServiceException("Ollama 返回错误响应，未保存服务端原文");
            }

            JsonArray data = json.getAsJsonArray("data");
            if (data == null || data.isEmpty()) {
                throw new ServiceException("Ollama 响应中缺少 data 向量数组");
            }

            if (data.size() != texts.size()) throw new ServiceException("模型返回向量条数与输入不符");
            List<List<Float>> results = new ArrayList<>(Collections.nCopies(texts.size(), null));
            int targetDim = candidate.getDimension();
            for (JsonElement el : data) {
                JsonObject obj = el.getAsJsonObject();
                if (!obj.has("index") || !obj.get("index").isJsonPrimitive()
                        || !obj.getAsJsonPrimitive("index").isNumber()) throw new ServiceException("模型响应缺少有效 index");
                int index;
                try { index = obj.get("index").getAsBigDecimal().intValueExact(); }
                catch (ArithmeticException e) { throw new ServiceException("模型响应 index 必须为整数"); }
                if (index < 0 || index >= results.size() || results.get(index) != null) throw new ServiceException("模型响应 index 越界或重复");
                JsonArray emb = obj.getAsJsonArray("embedding");
                if (emb == null || emb.size() != targetDim) throw new ServiceException("模型实际输出维度与配置不符，禁止补零");
                List<Float> vector = new ArrayList<>(targetDim);
                for (JsonElement value : emb) {
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new ServiceException("向量元素必须为有限数值");
                    float number = value.getAsFloat();
                    if (!Float.isFinite(number)) throw new ServiceException("向量元素必须为有限数值");
                    vector.add(number);
                }
                results.set(index, vector);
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
