package com.documind.kb.service.impl;

import cn.hutool.crypto.SecureUtil;
import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.ingestion.IngestionPolicy;
import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class DocumentConfigFingerprints {
    private final KnowledgeDocumentExtractionService extractions;
    private final DocumentChunkingService chunking;
    private final IngestionPolicy policy;
    private final ObjectMapper json;
    private final KnowledgeBaseMapper bases;
    private final EmbeddingModelRegistry models;

    record Snapshot(String parse, String chunk, String index, String config, String legacyIndex,
                    String embeddingSignature) {
        Snapshot(String parse, String chunk, String index, String config) {
            this(parse, chunk, index, config, null, null);
        }

        String staleStage(KnowledgeDocumentDO document) {
            return staleStage(document, null);
        }

        String staleStage(KnowledgeDocumentDO document, String knownSignature) {
            if (!parse.equals(document.getParseFingerprint())) return "parse";
            if (!chunk.equals(document.getChunkFingerprint())) return "chunk";
            if (knownSignature != null && !knownSignature.equals(embeddingSignature)) return "index";
            if (!index.equals(document.getIndexFingerprint())
                    && (legacyIndex == null || !legacyIndex.equals(document.getIndexFingerprint()))) return "index";
            return null;
        }
    }

    Snapshot target(KnowledgeDocumentDO document, KnowledgeBaseDO base, String extractionId) {
        var parse = extractions.inputs(document);
        var chunk = chunking.resolve(document.getChunkStrategy(), document.getChunkConfig());
        var chunkSettings = Map.of("chunkStrategy", chunk.mode().getValue(),
                "chunkConfig", chunk.options().toConfigMap());
        var indexSettings = new LinkedHashMap<String, Object>(chunkSettings);
        indexSettings.put("documentName", document.getDocName());
        indexSettings.put("embeddingModel", base.getEmbeddingModel());
        String embeddingSignature = embeddingSignature(base);
        indexSettings.put("vectorEnabled", policy.vector(base));
        indexSettings.put("keywordEnabled", policy.keyword(base));
        indexSettings.put("enrichmentConfig",
                json.convertValue(policy.enrichment(base), new TypeReference<Map<String, Object>>() {}));
        String legacyIndex = null;
        if (embeddingSignature != null) {
            if (document.getIndexFingerprint() != null && !read(document.getPublishedConfig()).has("embeddingModelSignature")) {
                legacyIndex = SecureUtil.sha256(encode(indexSettings));
            }
            indexSettings.put("embeddingModelSignature", embeddingSignature);
        }

        var config = new LinkedHashMap<>(indexSettings);
        config.put("sourceKey", parse.sourceKey());
        config.put("fileType", parse.fileType());
        config.put("parserEngine", parse.engine());
        config.put("parserConfig", read(parse.config()));
        config.put("parserCacheIdentity", parse.cacheIdentity());
        config.put("deferImageOcr", parse.deferImageOcr());
        config.put("extractionId", extractionId);
        return new Snapshot(parse.fingerprint(), SecureUtil.sha256(encode(chunkSettings)),
                SecureUtil.sha256(encode(indexSettings)), encode(config), legacyIndex, embeddingSignature);
    }

    void requireSameEmbeddingModel(KnowledgeDocumentDO document, KnowledgeBaseDO base) {
        JsonNode published = read(document.getPublishedConfig());
        String publishedModel = published.path("embeddingModel").asText(null);
        String publishedSignature = published.path("embeddingModelSignature").asText(null);
        String targetModel = base.getEmbeddingModel();
        boolean changedModel = publishedModel != null && !Objects.equals(publishedModel, targetModel);
        boolean changedSignature = publishedSignature != null && policy.vector(base)
                && !Objects.equals(publishedSignature, embeddingSignature(base));
        if ((changedModel || changedSignature) && bases.hasIndexedData(base.getId(), base.getCollectionName())
                && (changedSignature || targetModel == null || !models.matches(publishedModel, models.resolve(targetModel).candidate()))) {
            throw new ClientException("知识库已有分块/向量，不能更换 Embedding 模型");
        }
    }

    private String embeddingSignature(KnowledgeBaseDO base) {
        return policy.vector(base) ? models.configuredSignature(base.getEmbeddingModel()) : null;
    }

    private JsonNode read(String value) {
        if (value == null) return json.nullNode();
        try {
            return json.readTree(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法读取文档配置", failure);
        }
    }

    private String encode(Object value) {
        try {
            return json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法保存文档配置", failure);
        }
    }
}
