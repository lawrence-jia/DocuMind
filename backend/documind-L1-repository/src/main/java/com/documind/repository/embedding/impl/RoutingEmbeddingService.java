package com.documind.repository.embedding.impl;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.embedding.EmbeddingClient;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.embedding.config.AiModelProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 路由式向量嵌入服务（严格对齐 Ragent RoutingEmbeddingService）
 * 匹配配置中的 ModelCandidate，分发到对应 Provider 的 EmbeddingClient
 */
@Slf4j
@Service
@Primary
public class RoutingEmbeddingService implements EmbeddingService {

    private final AiModelProperties properties;
    private final Map<String, EmbeddingClient> clientsByProvider;

    public RoutingEmbeddingService(AiModelProperties properties, List<EmbeddingClient> clients) {
        this.properties = properties;
        this.clientsByProvider = clients.stream()
                .collect(Collectors.toMap(EmbeddingClient::provider, Function.identity(), (a, b) -> a));
    }

    @Override
    public List<Float> embed(String text, String modelId) {
        AiModelProperties.ModelCandidate candidate = resolveCandidate(modelId);
        EmbeddingClient client = resolveClient(candidate);
        return client.embed(text, candidate);
    }

    @Override
    public List<List<Float>> embedBatch(List<String> texts, String modelId) {
        AiModelProperties.ModelCandidate candidate = resolveCandidate(modelId);
        EmbeddingClient client = resolveClient(candidate);
        return client.embedBatch(texts, candidate);
    }

    private AiModelProperties.ModelCandidate resolveCandidate(String modelId) {
        List<AiModelProperties.ModelCandidate> candidates = properties.getEmbedding().getCandidates();
        if (candidates == null || candidates.isEmpty()) {
            throw new ServiceException("系统未配置任何 Embedding 模型候选");
        }

        if (modelId != null) {
            for (AiModelProperties.ModelCandidate c : candidates) {
                if (modelId.equalsIgnoreCase(c.getId()) || modelId.equalsIgnoreCase(c.getModel())) {
                    return c;
                }
            }
        }

        // 回退默认模型
        String defaultId = properties.getEmbedding().getDefaultModel();
        if (defaultId != null) {
            for (AiModelProperties.ModelCandidate c : candidates) {
                if (defaultId.equalsIgnoreCase(c.getId())) {
                    return c;
                }
            }
        }

        return candidates.get(0);
    }

    private EmbeddingClient resolveClient(AiModelProperties.ModelCandidate candidate) {
        String provider = candidate.getProvider() != null ? candidate.getProvider().toLowerCase() : "ollama";
        EmbeddingClient client = clientsByProvider.get(provider);
        if (client == null) {
            throw new ServiceException("未找到支持提供商 [" + provider + "] 的 Embedding 客户端");
        }
        return client;
    }
}
