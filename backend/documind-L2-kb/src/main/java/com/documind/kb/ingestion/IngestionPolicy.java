package com.documind.kb.ingestion;

import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.service.impl.ChunkEnrichmentProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class IngestionPolicy {
    private final ChunkEnrichmentProperties defaults;
    private final ObjectMapper json;

    public boolean vector(KnowledgeBaseDO kb) {
        return !Boolean.FALSE.equals(kb.getVectorEnabled());
    }

    public boolean keyword(KnowledgeBaseDO kb) {
        return !Boolean.FALSE.equals(kb.getKeywordEnabled());
    }

    public ChunkEnrichmentProperties enrichment(KnowledgeBaseDO kb) {
        try {
            var result =
                    json.readValue(
                            json.writeValueAsString(defaults), ChunkEnrichmentProperties.class);
            if (kb.getEnrichmentConfig() != null && !kb.getEnrichmentConfig().isBlank())
                json.readerForUpdating(result).readValue(kb.getEnrichmentConfig());
            validate(result);
            return result;
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("知识增强配置无效", e);
        }
    }

    public String normalize(String value) {
        if (value == null) return null;
        try {
            var node = json.readTree(value);
            if (!node.isObject()) throw new IllegalArgumentException("增强配置必须为 JSON 对象");
            var allowed =
                    java.util.Set.of(
                            "summary",
                            "questions",
                            "graph",
                            "autoTag",
                            "wiki",
                            "modelId",
                            "questionsPerChunk",
                            "maxInputChars",
                            "leaseSeconds",
                            "maxAttempts",
                            "wikiDebounceSeconds",
                            "finalizationTimeoutSeconds",
                            "allowNewTags",
                            "maxTags");
            var fields = node.fieldNames();
            while (fields.hasNext())
                if (!allowed.contains(fields.next()))
                    throw new IllegalArgumentException("增强配置包含不支持的字段");
            var result = json.readValue(value, ChunkEnrichmentProperties.class);
            validate(result);
            return json.writeValueAsString(node);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("知识增强配置无效", e);
        }
    }

    public void validate(ChunkEnrichmentProperties p) {
        if (p.enabled() && (p.getModelId() == null || p.getModelId().isBlank()))
            throw new IllegalArgumentException("开启知识增强需要选择已配置的 Chat 模型");
        if (p.getMaxInputChars() < 1000
                || p.getMaxInputChars() > 100000
                || p.getQuestionsPerChunk() < 1
                || p.getQuestionsPerChunk() > 10
                || p.getLeaseSeconds() < 60
                || p.getMaxAttempts() < 1
                || p.getMaxAttempts() > 10
                || p.getWikiDebounceSeconds() < 0
                || p.getWikiDebounceSeconds() > 3600
                || p.getFinalizationTimeoutSeconds() < 60
                || p.getMaxTags() < 1
                || p.getMaxTags() > 20) throw new IllegalArgumentException("知识增强配置超出允许范围");
    }
}
