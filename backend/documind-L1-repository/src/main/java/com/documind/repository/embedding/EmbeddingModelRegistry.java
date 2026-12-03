package com.documind.repository.embedding;

import cn.hutool.crypto.SecureUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.vector.config.RagVectorProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 管理配置与实际向量化使用同一解析规则；显式指定的错误模型不得回退成另一个模型。 */
@Component
public class EmbeddingModelRegistry {
    private static final ObjectWriter SIGNATURE_JSON = new ObjectMapper().writer();

    private final AiModelProperties properties;
    private final RagVectorProperties vectors;
    private final Map<String, EmbeddingClient> clients;

    public EmbeddingModelRegistry(AiModelProperties properties, RagVectorProperties vectors, List<EmbeddingClient> clients) {
        this.properties = properties;
        this.vectors = vectors;
        this.clients = clients.stream().collect(Collectors.toMap(
                client -> client.provider().toLowerCase(Locale.ROOT), Function.identity()));
    }

    public ResolvedModel resolve(String modelId) {
        String selected = selectedModel(modelId);
        if (!StringUtils.hasText(selected)) throw new ClientException("请配置默认 Embedding 模型");
        var candidate = find(selected);
        if (candidate == null) throw new ClientException("Embedding 模型不存在: " + selected);
        if (!Boolean.TRUE.equals(candidate.getEnabled())) throw new ClientException("Embedding 模型未启用: " + selected);
        if (!StringUtils.hasText(candidate.getId()) || !StringUtils.hasText(candidate.getModel())) {
            throw new ClientException("Embedding 模型缺少 ID 或模型名称");
        }
        String provider = provider(candidate);
        EmbeddingClient client = clients.get(provider);
        if (client == null) throw new ClientException("未配置 Embedding 提供商客户端: " + provider);
        if (candidate.getDimension() == null || candidate.getDimension() != vectors.getDimension() || vectors.getDimension() <= 0) {
            throw new ClientException("Embedding 模型维度必须与向量库维度 " + vectors.getDimension() + " 一致");
        }
        if (!StringUtils.hasText(candidate.getUrl())) throw new ClientException("Embedding 模型服务地址未配置");
        try {
            URI url = URI.create(candidate.getUrl());
            if (!("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme())) || url.getHost() == null) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new ClientException("Embedding 模型服务地址必须为有效的 HTTP/HTTPS 地址");
        }
        return new ResolvedModel(candidate, client);
    }

    /** 读取已配置的模型空间，供配置变更检测使用，无需请求模型服务。 */
    public String configuredSignature(String modelId) {
        var candidate = find(selectedModel(modelId));
        if (candidate == null || !StringUtils.hasText(candidate.getModel()) || !StringUtils.hasText(candidate.getUrl())) {
            return null;
        }
        var client = clients.get(provider(candidate));
        return client == null ? null : new ResolvedModel(candidate, client).signature();
    }

    /** 兼容旧知识库保存的底层模型名；同一个模型别名规范化不属于切换模型。 */
    public boolean matches(String stored, AiModelProperties.ModelCandidate expected) {
        var found = find(stored);
        return found != null && found.getId().equalsIgnoreCase(expected.getId());
    }

    private String selectedModel(String modelId) {
        return StringUtils.hasText(modelId) ? modelId.trim() : properties.getEmbedding().getDefaultModel();
    }

    private static String provider(AiModelProperties.ModelCandidate candidate) {
        return StringUtils.hasText(candidate.getProvider()) ? candidate.getProvider().trim().toLowerCase(Locale.ROOT) : "ollama";
    }

    private AiModelProperties.ModelCandidate find(String model) {
        if (!StringUtils.hasText(model)) return null;
        String selected = model.trim();
        var candidates = properties.getEmbedding().getCandidates();
        // ID 优先，再兼容底层模型名；显式未知值始终返回不存在。
        return candidates.stream().filter(c -> selected.equalsIgnoreCase(c.getId())).findFirst()
                .orElseGet(() -> candidates.stream().filter(c -> selected.equalsIgnoreCase(c.getModel())).findFirst().orElse(null));
    }

    public record ResolvedModel(AiModelProperties.ModelCandidate candidate, EmbeddingClient client) {
        public String signature() {
            try {
                // Keep the original vector metadata format so existing signed vectors remain comparable.
                return SecureUtil.sha256(SIGNATURE_JSON.writeValueAsString(List.of(
                        client.provider(), candidate.getModel(), candidate.getUrl())));
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("无法保存 Embedding 模型签名", failure);
            }
        }
    }
}
