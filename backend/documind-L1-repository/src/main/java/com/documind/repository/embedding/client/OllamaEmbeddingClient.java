package com.documind.repository.embedding.client;

import com.documind.repository.embedding.config.AiModelProperties;
import com.google.gson.JsonObject;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/** Ollama 本地服务使用根地址，由模型自身决定向量维度。 */
@Component
public class OllamaEmbeddingClient extends OpenAiEmbeddingClient {
    public OllamaEmbeddingClient(@Qualifier("syncHttpClient") OkHttpClient http) {
        super(http);
    }

    @Override
    public String provider() {
        return "ollama";
    }

    @Override
    protected Request.Builder configure(AiModelProperties.ModelCandidate candidate, JsonObject body) {
        String root = candidate.getUrl() == null ? "http://localhost:11434" : candidate.getUrl();
        return new Request.Builder().url(root.replaceAll("/+$", "") + "/v1/embeddings");
    }
}
