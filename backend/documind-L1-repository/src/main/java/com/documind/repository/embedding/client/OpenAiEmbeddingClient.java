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

/** OpenAI 兼容的文本向量接口。url 为含版本号的 Base URL。 */
@Slf4j
@Component
public class OpenAiEmbeddingClient implements EmbeddingClient {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private final OkHttpClient http;

    public OpenAiEmbeddingClient(@Qualifier("syncHttpClient") OkHttpClient http) {
        this.http = http.newBuilder().retryOnConnectionFailure(false).followRedirects(false).build();
    }

    @Override
    public String provider() {
        return "openai";
    }

    protected Request.Builder configure(AiModelProperties.ModelCandidate candidate, JsonObject body) {
        String key = candidate.getApiKey();
        if (key == null || key.isBlank() || key.startsWith("${")) {
            throw new ServiceException("请配置 Embedding API 密钥");
        }
        if (candidate.isSendDimensions()) body.addProperty("dimensions", candidate.getDimension());
        body.addProperty("encoding_format", "float");
        return new Request.Builder().url(candidate.getUrl().replaceAll("/+$", "") + "/embeddings")
                .header("Authorization", "Bearer " + key.trim());
    }

    @Override
    public List<Float> embed(String text, AiModelProperties.ModelCandidate candidate) {
        return embedBatch(List.of(text), candidate).get(0);
    }

    @Override
    public List<List<Float>> embedBatch(List<String> texts, AiModelProperties.ModelCandidate candidate) {
        return embedWithUsage(texts, candidate).vectors();
    }

    @Override
    public Batch embedWithUsage(List<String> texts, AiModelProperties.ModelCandidate candidate) {
        if (texts == null || texts.isEmpty()) return new Batch(List.of(), 0);
        JsonObject body = new JsonObject();
        body.addProperty("model", candidate.getModel());
        JsonArray input = new JsonArray();
        texts.forEach(input::add);
        body.add("input", input);
        Request.Builder builder = configure(candidate, body);
        Request request = builder.post(RequestBody.create(body.toString(), JSON)).build();

        long start = System.nanoTime();
        try (Response response = http.newCall(request).execute()) {
            if (response.code() == 429) throw new RateLimited(provider(), response.header("Retry-After"));
            if (!response.isSuccessful()) {
                throw new ServiceException(provider() + " 向量化请求失败: HTTP " + response.code());
            }
            if (response.body() == null) throw new ServiceException("向量服务响应为空");
            JsonObject json = JsonParser.parseString(response.body().string()).getAsJsonObject();
            if (json.has("error") || !json.has("data") || !json.get("data").isJsonArray()) {
                throw new ServiceException("向量服务响应缺少有效 data 数组");
            }
            JsonArray data = json.getAsJsonArray("data");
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

            int tokens = tokenCount(json.get("usage"));
            log.info("{} embedding 成功 - 模型: {}, 批次大小: {}, 输出维度: {}, 耗时: {}ms, tokens: {}",
                    provider(), candidate.getModel(), texts.size(), targetDim, (System.nanoTime() - start) / 1_000_000, tokens);
            return new Batch(results, tokens);
        } catch (IOException e) {
            throw new ServiceException(provider() + " 向量服务连接异常: " + e.getClass().getSimpleName());
        } catch (com.google.gson.JsonParseException | IllegalStateException | ClassCastException | NumberFormatException e) {
            throw new ServiceException("向量服务返回的数据格式不正确");
        }
    }

    private static int tokenCount(JsonElement usage) {
        if (usage == null || !usage.isJsonObject()) return 0;
        for (String field : List.of("total_tokens", "prompt_tokens")) {
            JsonElement item = usage.getAsJsonObject().get(field);
            if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) continue;
            try {
                int value = item.getAsBigDecimal().intValueExact();
                if (value > 0) return value;
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Optional usage metadata must never invalidate otherwise usable vectors.
            }
        }
        return 0;
    }
}
