package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.documind.doc.parser.DocumentExtraction;
import com.documind.doc.parser.DocumentExtractor;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentExtractionDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.repository.storage.FileStorageService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Extraction cache is keyed by immutable source and parser options, independently of indexing. */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentExtractionService {
    private final KnowledgeDocumentMapper documents;
    private final com.documind.kb.dao.mapper.KnowledgeBaseMapper bases;
    private final KnowledgeDocumentExtractionMapper extractions;
    private final FileStorageService storage;
    private final DocumentExtractor extractor;
    private final ObjectMapper json;
    private final ResourceExtractionProcessor assets;
    private final com.documind.repository.resource.ResourceCatalog resources;
    private final PlatformTransactionManager transactions;

    @org.springframework.beans.factory.annotation.Value("${rag.document.multimodal.enabled:true}")
    private boolean deferImageOcr=true;

    public record View(String id, DocumentExtraction document) {}

    public View extract(KnowledgeDocumentDO document, boolean force) {
        if (bases.selectById(document.getKbId()) == null) throw new ClientException("知识库不存在");
        String engine = extractor.normalizeEngine(document.getParserEngine());
        String config = extractor.normalizeConfig(document.getParserConfig());
        String sourceKey =
                document.getFileHash() == null
                        ? hash(document.getFileUrl())
                        : document.getFileHash();
        String id =
                hash(
                        document.getId()
                                + "\n"
                                + sourceKey
                                + "\n"
                                + document.getFileType()
                                + "\n"
                                + engine
                                + "\n"
                                + config
                                + "\n"
                                + extractor.cacheIdentity()
                                + ":resource-catalog-v2-image-tasks:"+deferImageOcr);
        if (!force) {
            var cached = extractions.selectById(id);
            if (cached != null) return new View(id, decode(cached.getResultJson()));
        }
        DocumentExtraction extracted;
        try (var input = storage.openStream(document.getFileUrl())) {
            String name = document.getDocName();
            if (com.documind.foundation.file.FileFormats.TEXT.contains(document.getFileType())
                    && !com.documind.foundation.file.FileFormats.extension(name)
                            .equals(document.getFileType())) name += "." + document.getFileType();
            if(deferImageOcr && "pdf".equals(document.getFileType()) && !"enhanced".equals(engine))
                extracted=extractor.extract(input,name,engine,config,true);
            else extracted=extractor.extract(input,name,engine,config);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("无法读取文档原件");
        }
        String actualHash = (String) extracted.metadata().get("source_sha256");
        if (document.getFileHash() != null
                && actualHash != null
                && !document.getFileHash().equals(actualHash))
            throw new ServiceException("原件内容与已登记 hash 不一致，解析结果未发布");
        extracted = assets.prepare(extracted, "kb:" + document.getKbId(), false);
        var bound = extracted;
        var metadata = new LinkedHashMap<>(bound.metadata());
        if (document.getFileHash() != null) metadata.put("source_sha256", document.getFileHash());
        DocumentExtraction result =
                new DocumentExtraction(
                        bound.markdown(),
                        bound.engine(),
                        metadata,
                        bound.sourceBlocks(),
                        bound.assets());
        String sourceHash = document.getFileHash() != null ? document.getFileHash() : actualHash;
        var anchored = new ArrayList<DocumentExtraction.SourceBlock>();
        for (var block : result.sourceBlocks()) {
            var locator = new LinkedHashMap<>(block.locator());
            if (sourceHash != null) locator.put("source_hash", sourceHash);
            anchored.add(new DocumentExtraction.SourceBlock(block.start(), block.end(), locator));
        }
        result =
                new DocumentExtraction(
                        result.markdown(),
                        result.engine(),
                        result.metadata(),
                        anchored,
                        result.assets());
        var persistedAssets = extracted.assets();
        var row = new KnowledgeDocumentExtractionDO();
        row.setId(id);
        row.setDocId(document.getId());
        row.setSourceKey(sourceKey);
        try {
            row.setResultJson(json.writeValueAsString(result));
        } catch (Exception e) {
            throw new ServiceException("无法保存文档解析结果");
        }
        var publishedDocument = result;
        new TransactionTemplate(transactions)
                .executeWithoutResult(
                        status -> {
                            // Serialize with deletion; a slow parser cannot resurrect a deleted
                            // document.
                            var current =
                                    documents.selectOne(
                                            new LambdaQueryWrapper<KnowledgeDocumentDO>()
                                                    .eq(
                                                            KnowledgeDocumentDO::getId,
                                                            document.getId())
                                                    .last("FOR UPDATE"));
                            if (current == null
                                    || bases.selectOne(
                                                    new LambdaQueryWrapper<
                                                                    com.documind.kb.dao.entity
                                                                            .KnowledgeBaseDO>()
                                                            .eq(
                                                                    com.documind.kb.dao.entity
                                                                                    .KnowledgeBaseDO
                                                                            ::getId,
                                                                    current.getKbId())
                                                            .last("FOR UPDATE"))
                                            == null) throw new ClientException("文档或知识库已删除，解析结果未保存");
                            assets.bind(
                                    publishedDocument,
                                    "knowledge_document",
                                    document.getId(),
                                    id,
                                    null);
                            extractions.saveResult(row);
                            var saved = new HashSet<String>();
                            for (var asset : persistedAssets)
                                if (saved.add(asset.id())
                                        && asset.originalRef()
                                                .startsWith(
                                                        com.documind.repository.resource
                                                                .ResourceCatalog.SCHEME))
                                    extractions.saveResourceAsset(
                                            id, asset.id(), asset.mimeType(), asset.originalRef());
                        });
        return new View(id, result);
    }

    public KnowledgeDocumentExtractionMapper.AssetRow asset(
            String docId, String extractionId, String assetId) {
        var asset = extractions.findAsset(extractionId, docId, assetId);
        if (asset == null) throw new ClientException("文档图片不存在");
        if (asset.content() == null && asset.resourceRef() != null)
            return new KnowledgeDocumentExtractionMapper.AssetRow(
                    asset.mimeType(),
                    resources.bytes(asset.resourceRef(), 64 * 1024 * 1024L),
                    asset.resourceRef());
        return asset;
    }

    public void deleteDocument(String docId) {
        resources.release("knowledge_document", docId);
        extractions.deleteDocument(docId);
    }

    private DocumentExtraction decode(String value) {
        try {
            return json.readValue(value, DocumentExtraction.class);
        } catch (Exception e) {
            throw new ServiceException("解析缓存无效，请重新解析文档");
        }
    }

    private static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
