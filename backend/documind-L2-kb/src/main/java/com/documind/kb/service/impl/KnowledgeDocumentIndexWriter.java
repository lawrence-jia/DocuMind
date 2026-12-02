package com.documind.kb.service.impl;

import cn.hutool.crypto.SecureUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.ingestion.*;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorChunk;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Post-chunk stages: durable chunks first, bounded model/index windows, then multimodal fan-in. */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentIndexWriter {
    public static final int INDEX_WINDOW_SIZE = 200;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final VectorStoreService vectorStoreService;
    private final KnowledgeDocumentTaskService taskService;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final com.documind.kb.multimodal.ImageEnrichmentService images;
    @Autowired private DocumentPostprocessingService postprocessing;
    @Autowired private ChunkEmbeddingService embeddings;
    @Autowired private com.documind.repository.embedding.EmbeddingModelRegistry models;
    @Autowired private RagVectorProperties vectorProperties;
    @Autowired private IngestionPolicy policy;
    @Autowired private IndexStorageLedger storage;
    @Autowired private IngestionStages stages;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private DocumentConfigFingerprints fingerprints;
    @Autowired private ApplicationEventPublisher events;

    public void process(
            KnowledgeDocumentDO doc,
            KnowledgeBaseDO kb,
            List<KnowledgeChunkDO> rows,
            KnowledgeDocumentChunkLogDO task,
            KnowledgeDocumentExtractionService.View extraction) {
        String stage = "preprocess";
        try {
            stages.record(task, stage, "running", Map.of(), null);
            validateScope(rows, doc, kb, task);
            var configuration = fingerprints.target(doc, kb, extraction.id());
            sanitize(rows, doc);
            var enrichment = policy.enrichment(kb);
            if (policy.vector(kb)
                    && (kb.getEmbeddingModel() == null || kb.getEmbeddingModel().isBlank()))
                throw new IllegalStateException("向量索引已开启，但未配置 Embedding 模型");
            String modelSignature = policy.vector(kb) ? modelSignature(kb.getEmbeddingModel()) : null;
            stages.record(task, stage, "done", Map.of("chunks", rows.size()), null);
            stage = "chunking";
            stages.record(task, stage, "running", Map.of("chunks_planned", rows.size()), null);
            tx(() -> stageChunks(doc, kb, rows, task));
            stage = "embedding";
            stages.record(
                    task,
                    stage,
                    "running",
                    Map.of(
                            "window_size",
                            INDEX_WINDOW_SIZE,
                            "total",
                            rows.stream().filter(c -> "text".equals(c.getChunkType())).count()),
                    null);
            var indexed = rows.stream().filter(c -> "text".equals(c.getChunkType())).toList();
            long start = System.nanoTime();
            Map<String, String> vectorSources =
                    policy.vector(kb) && !indexed.isEmpty() ? previousVectorSources(doc, kb, modelSignature) : Map.of();
            for (int offset = 0; offset < indexed.size(); offset += INDEX_WINDOW_SIZE) {
                var window =
                        indexed.subList(
                                offset, Math.min(indexed.size(), offset + INDEX_WINDOW_SIZE));
                check(task, kb);
                var misses = new ArrayList<ChunkEmbeddingService.ChunkItem>();
                var copies = new ArrayList<Object[]>();
                if (policy.vector(kb)) {
                    for (var chunk : window) {
                        var item = embeddingItem(chunk, kb.getEmbeddingModel(), modelSignature);
                        String hash = (String) item.metadata().get("embedding_input_sha256");
                        String sourceId = vectorSources.putIfAbsent(hash, item.chunkId());
                        if (sourceId == null) misses.add(item);
                        else copies.add(new Object[] {item.chunkId(), kb.getCollectionName(),
                                item.content(), stages.encode(item.metadata()), sourceId});
                    }
                }
                List<VectorChunk> vectors = misses.isEmpty() ? List.of() : embeddings.embedChunks(
                        misses, kb.getEmbeddingModel(), vectorProperties.getDimension());
                final int written = offset + window.size();
                tx(
                        () -> {
                            check(task, kb);
                            if (!vectors.isEmpty())
                                vectorStoreService.indexDocumentChunks(
                                        kb.getCollectionName(), doc.getId(), vectors);
                            copyVectors(copies);
                            stages.record(
                                    task,
                                    "embedding",
                                    "running",
                                    Map.of(
                                            "window_size",
                                            INDEX_WINDOW_SIZE,
                                            "processed",
                                            written,
                                            "total",
                                            indexed.size()),
                                    null);
                        });
            }
            task.setEmbedDuration((System.nanoTime() - start) / 1_000_000);
            stages.record(
                    task,
                    stage,
                    policy.vector(kb) || policy.keyword(kb) ? "done" : "skipped",
                    Map.of(
                            "vector",
                            policy.vector(kb),
                            "keyword",
                            policy.keyword(kb),
                            "chunks",
                            indexed.size()),
                    null);
            stage = "multimodal";
            tx(() -> publish(doc, kb, rows, task, extraction, enrichment, configuration));
        } catch (RuntimeException failure) {
            rollback(doc.getId(), task.getTaskVersion());
            stages.record(task, stage, "failed", Map.of(), failure.getMessage());
            throw failure;
        }
    }

    private void validateScope(
            List<KnowledgeChunkDO> rows,
            KnowledgeDocumentDO doc,
            KnowledgeBaseDO kb,
            KnowledgeDocumentChunkLogDO task) {
        if (!Objects.equals(doc.getId(), task.getDocId())
                || !Objects.equals(doc.getKbId(), kb.getId())
                || !Objects.equals(doc.getChunkVersion(), task.getTaskVersion()))
            throw new IllegalStateException("分块来源版本不一致");
        for (var c : rows)
            if (!Objects.equals(doc.getId(), c.getDocId())
                    || !Objects.equals(kb.getId(), c.getKbId()))
                throw new IllegalStateException("分块归属不一致");
    }

    private void sanitize(List<KnowledgeChunkDO> rows, KnowledgeDocumentDO doc) {
        String docName = Utf8Text.clean(doc.getDocName());
        for (var c : rows) {
            String clean = Utf8Text.clean(c.getContent());
            if (!Objects.equals(clean, c.getContent())) {
                c.setStartOffset(null);
                c.setEndOffset(null);
                c.setSourceLocators("[]");
            }
            c.setContent(clean);
            c.setContextBody(Utf8Text.clean(c.getContextBody()));
            c.setContextHeader(Utf8Text.clean(c.getContextHeader()));
            c.setImageRef(Utf8Text.clean(c.getImageRef()));
            c.setPublished(false);
            c.setParseVersion(doc.getChunkVersion());
            c.setContentHash(SecureUtil.sha256(clean));
            c.setCharCount(clean.codePointCount(0, clean.length()));
            c.setTokenCount(Math.max(1, clean.length() / 2));
            c.buildIndexContent(docName);
        }
    }

    private void stageChunks(
            KnowledgeDocumentDO doc,
            KnowledgeBaseDO kb,
            List<KnowledgeChunkDO> rows,
            KnowledgeDocumentChunkLogDO task) {
        var current = check(task, kb);
        if (Objects.equals(current.getPublishedParseVersion(), task.getTaskVersion()))
            throw new IllegalStateException("分块版本已发布");
        long start = System.nanoTime();
        long bytes = 0;
        for (int i = 0; i < rows.size(); i += INDEX_WINDOW_SIZE)
            bytes +=
                    storage.estimate(
                            rows.subList(i, Math.min(rows.size(), i + INDEX_WINDOW_SIZE)),
                            policy.vector(kb),
                            policy.keyword(kb),
                            vectorProperties.getDimension());
        storage.reserve(kb, doc.getId(), task.getTaskVersion(), "source", bytes);
        for (var c : rows) chunkMapper.insert(c);
        stages.record(
                task,
                "chunking",
                "done",
                Map.of("chunks_written", rows.size(), "estimated_bytes", bytes),
                null);
        task.setPersistDuration((System.nanoTime() - start) / 1_000_000);
    }

    private void publish(
            KnowledgeDocumentDO doc,
            KnowledgeBaseDO kb,
            List<KnowledgeChunkDO> rows,
            KnowledgeDocumentChunkLogDO task,
            KnowledgeDocumentExtractionService.View extraction,
            ChunkEnrichmentProperties enrichment,
            DocumentConfigFingerprints.Snapshot configuration) {
        KnowledgeDocumentDO predecessor = null;
        KnowledgeDocumentDO lockedSuccessor = null;
        if (doc.getSupersedesDocId() != null && Objects.equals(doc.getPublishedParseVersion(), 0L)) {
            // Use the same order as manual governance updates and source reconciliation.
            var locked = documentMapper.selectList(Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                    .in(KnowledgeDocumentDO::getId, doc.getId(), doc.getSupersedesDocId())
                    .orderByAsc(KnowledgeDocumentDO::getId).last("FOR UPDATE"));
            predecessor = locked.stream().filter(row -> doc.getSupersedesDocId().equals(row.getId()))
                    .findFirst().orElse(null);
            lockedSuccessor = locked.stream().filter(row -> doc.getId().equals(row.getId())).findFirst().orElse(null);
        }
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        boolean validatedSuccessor = lockedSuccessor != null && Objects.equals(lockedSuccessor.getPublishedParseVersion(), 0L)
                && lockedSuccessor.getSupersedesDocId() != null;
        if (validatedSuccessor) {
            DocumentSupersession.validateSuccessor(lockedSuccessor, now);
        }
        var current = check(task, kb);
        long previousVersion = current.getPublishedParseVersion();
        long version = task.getTaskVersion();
        if (previousVersion == version) throw new IllegalStateException("分块版本已发布");
        if (task.getReprocessStage() != null && !"active".equals(current.getLifecycleStatus()))
            throw new ClientException("文档已失效，重跑结果未发布");
        if (previousVersion == 0 && current.getSupersedesDocId() != null) {
            if (!validatedSuccessor) DocumentSupersession.validateSuccessor(current, now);
            if (predecessor == null || !doc.getKbId().equals(predecessor.getKbId())
                    || !"active".equals(predecessor.getLifecycleStatus())
                    || !Integer.valueOf(1).equals(predecessor.getEnabled())
                    || predecessor.getPublishedParseVersion() == null || predecessor.getPublishedParseVersion() <= 0
                    || !Objects.equals(current.getSupersedesDocId(), predecessor.getId())
                    || !Objects.equals(current.getDocFamilyId(),
                            Objects.requireNonNullElse(predecessor.getDocFamilyId(), predecessor.getId()))) {
                throw new ClientException("被取代文档的状态或家族已变化，新版本未发布");
            }
            DocumentSupersession.handoff(documentMapper, predecessor, current, current.getUpdatedBy(), now);
        }
        jdbc.update(
                "UPDATE t_knowledge_chunk SET published=TRUE WHERE doc_id=? AND parse_version=? AND deleted=0",
                doc.getId(),
                version);
        int count =
                (int) rows.stream().filter(c -> !"parent_text".equals(c.getChunkType())).count();
        task.setChunkCount(count);
        task.setStage("multimodal");
        documentMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getId, doc.getId())
                        .set(KnowledgeDocumentDO::getPublishedParseVersion, version)
                        .set(KnowledgeDocumentDO::getParseFingerprint, configuration.parse())
                        .set(KnowledgeDocumentDO::getChunkFingerprint, configuration.chunk())
                        .set(KnowledgeDocumentDO::getIndexFingerprint, configuration.index())
                        .set(KnowledgeDocumentDO::getPublishedConfig, configuration.config(),
                                "typeHandler=com.documind.foundation.database.JsonbTypeHandler")
                        .set(KnowledgeDocumentDO::getFileUrl, doc.getFileUrl())
                        .set(KnowledgeDocumentDO::getDocName, doc.getDocName())
                        .set(KnowledgeDocumentDO::getFileType, doc.getFileType())
                        .set(KnowledgeDocumentDO::getFileSize, doc.getFileSize())
                        .set(KnowledgeDocumentDO::getFileHash, doc.getFileHash())
                        .set(KnowledgeDocumentDO::getChunkCount, count)
                        .set(
                                KnowledgeDocumentDO::getChunkingDiagnostics,
                                doc.getChunkingDiagnostics(),
                                "typeHandler=com.documind.foundation.database.JsonbTypeHandler")
                        .set(KnowledgeDocumentDO::getUpdateTime, new Date()));
        jdbc.update(
                """
                UPDATE t_knowledge_document SET pending_subtasks_count=0,processing_errors='[]',
                    summary=NULL,summary_profile=NULL,processing_config=?::jsonb WHERE id=?
                """,
                stages.encode(
                        Map.of(
                                "enrichment", enrichment,
                                "vector", policy.vector(kb),
                                "keyword", policy.keyword(kb),
                                "embeddingModel", Objects.requireNonNullElse(kb.getEmbeddingModel(), ""))),
                doc.getId());
        storage.commit(doc.getId(), version, "source");
        images.retireVersion(doc.getId(), previousVersion);
        postprocessing.retireVersion(doc.getId(), previousVersion);
        jdbc.update(
                """
                DELETE FROM t_knowledge_vector v USING t_knowledge_chunk c
                WHERE v.id=c.id AND c.doc_id=? AND c.parse_version=?
                """,
                doc.getId(), previousVersion);
        jdbc.update("DELETE FROM t_knowledge_chunk WHERE doc_id=? AND parse_version=?",
                doc.getId(), previousVersion);
        storage.retire(doc.getId(), previousVersion);
        taskService.publishSource(task, doc);
        taskService.recordProgress(task);
        stages.record(task, "multimodal", "running", Map.of(), null);
        boolean pending = images.plan(doc, task, rows, extraction.document());
        if (pending) {
            jdbc.update(
                    "UPDATE t_knowledge_document_chunk_log SET deadline=GREATEST(deadline,CURRENT_TIMESTAMP+interval '6 hours') WHERE id=?",
                    task.getId());
        } else {
            stages.record(task, "multimodal", "skipped", Map.of("images", 0), null);
            postprocessing.plan(doc, task);
        }
        events.publishEvent(new KnowledgeDocumentServiceImpl.DocumentGovernanceChanged(kb.getCollectionName()));
    }

    private String modelSignature(String model) {
        var resolved = models.resolve(model);
        // Configuration IDs can continue to exist after the provider, model or deployment changes.
        return SecureUtil.sha256(stages.encode(List.of(
                resolved.client().provider(), resolved.candidate().getModel(), resolved.candidate().getUrl())));
    }

    private Map<String, String> previousVectorSources(
            KnowledgeDocumentDO doc, KnowledgeBaseDO kb, String modelSignature) {
        // The map is scoped to this model and dimension. Keep IDs so reuse never loads vectors into memory.
        return jdbc.query(
                """
                SELECT v.metadata->>'embedding_input_sha256' AS input_hash, v.id
                FROM t_knowledge_document d
                JOIN t_knowledge_chunk c ON c.doc_id=d.id AND c.kb_id=d.kb_id
                    AND c.parse_version=d.published_parse_version AND c.published AND c.deleted=0
                JOIN t_knowledge_vector v ON v.id=c.id AND v.collection_name=?
                    AND v.metadata->>'doc_id'=d.id AND v.content=c.content
                WHERE d.id=? AND d.deleted=0 AND v.metadata->>'embedding_model'=?
                  AND v.metadata->>'embedding_model_signature'=?
                  AND v.metadata->>'embedding_dimension'=? AND vector_dims(v.embedding)=?
                  AND v.metadata->>'embedding_input_sha256' IS NOT NULL
                """,
                rs -> {
                    var sources = new HashMap<String, String>();
                    while (rs.next()) sources.putIfAbsent(rs.getString("input_hash"), rs.getString("id"));
                    return sources;
                },
                kb.getCollectionName(), doc.getId(), kb.getEmbeddingModel(), modelSignature,
                Integer.toString(vectorProperties.getDimension()), vectorProperties.getDimension());
    }

    private ChunkEmbeddingService.ChunkItem embeddingItem(
            KnowledgeChunkDO c, String model, String modelSignature) {
        String input = c.embeddingContent();
        return new ChunkEmbeddingService.ChunkItem(c.getId(), c.getChunkIndex(), c.getContent(),
                Map.of(
                        "doc_id", c.getDocId(),
                        "kb_id", c.getKbId(),
                        "parse_version", c.getParseVersion(),
                        "chunk_type", c.getChunkType(),
                        "chunk_index", c.getChunkIndex(),
                        "embedding_input_sha256", SecureUtil.sha256(input),
                        "embedding_model", model,
                        "embedding_model_signature", modelSignature,
                        "embedding_dimension", vectorProperties.getDimension()),
                input);
    }

    private void copyVectors(List<Object[]> copies) {
        if (copies.isEmpty()) return;
        int[] inserted = jdbc.batchUpdate(
                """
                INSERT INTO t_knowledge_vector(id,collection_name,content,metadata,embedding)
                SELECT ?,?,?,?::jsonb,embedding FROM t_knowledge_vector WHERE id=?
                """,
                copies);
        if (Arrays.stream(inserted).anyMatch(count -> count == 0))
            throw new IllegalStateException("复用向量时来源已失效");
    }

    private KnowledgeDocumentDO check(KnowledgeDocumentChunkLogDO task, KnowledgeBaseDO expected) {
        var current = taskService.requireRunning(task);
        var actual = knowledgeBaseMapper.selectById(expected.getId());
        if (actual == null
                || !Objects.equals(actual.getEmbeddingModel(), expected.getEmbeddingModel())
                || !Objects.equals(actual.getCollectionName(), expected.getCollectionName())
                || policy.vector(actual) != policy.vector(expected)
                || policy.keyword(actual) != policy.keyword(expected)
                || !Objects.equals(actual.getEnrichmentConfig(), expected.getEnrichmentConfig()))
            throw new IllegalStateException("知识库配置已变化，本次索引结果未发布");
        return current;
    }

    private void tx(Runnable action) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> action.run());
    }

    public void rollback(String doc, long version) {
        tx(() -> stages.discardCandidate(doc, version, false));
    }

    @Scheduled(fixedDelayString = "${rag.document.index-cleanup-ms:60000}")
    public void recoverStaged() {
        var attempts = jdbc.queryForList(
                """
                SELECT a.doc_id,a.parse_version FROM (
                    SELECT doc_id,parse_version FROM t_knowledge_chunk WHERE NOT published AND parse_version IS NOT NULL
                    UNION
                    SELECT doc_id,parse_version FROM t_document_index_allocation WHERE status='reserved'
                ) a LEFT JOIN t_knowledge_document d ON d.id=a.doc_id
                WHERE d.published_parse_version IS DISTINCT FROM a.parse_version
                  AND (d.id IS NULL OR d.deleted=1 OR d.enabled<>1
                       OR d.status NOT IN ('running','finalizing') OR d.chunk_version<>a.parse_version)
                """);
        for (var row : attempts) {
            String doc = (String) row.get("doc_id");
            long version = ((Number) row.get("parse_version")).longValue();
            tx(() -> stages.discardCandidate(doc, version, true));
        }
    }
}
