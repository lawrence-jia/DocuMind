package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.doc.parser.DocumentExtraction;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.ingestion.*;
import com.documind.kb.service.KnowledgeGraphSyncService;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.documind.repository.vector.model.VectorChunk;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final KnowledgeGraphSyncService graphSyncService;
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
    @Autowired(required = false) private KbTermEmbeddingService termEmbeddings;
    @Autowired(required = false) private AutoTermMappingSyncService autoTermMappings;

    public void process(
            KnowledgeDocumentDO doc,
            KnowledgeBaseDO kb,
            List<KnowledgeChunkDO> rows,
            KnowledgeDocumentChunkLogDO task,
            DocumentExtraction extraction) {
        String stage = "preprocess";
        try {
            stages.record(task, stage, "running", Map.of(), null);
            validateScope(rows, doc, kb, task);
            sanitize(rows, doc);
            var enrichment = policy.enrichment(kb);
            if (policy.vector(kb)
                    && (kb.getEmbeddingModel() == null || kb.getEmbeddingModel().isBlank()))
                throw new IllegalStateException("向量索引已开启，但未配置 Embedding 模型");
            if (policy.vector(kb)) models.resolve(kb.getEmbeddingModel());
            stages.record(task, stage, "done", Map.of("chunks", rows.size()), null);
            stage = "chunking";
            stages.record(task, stage, "running", Map.of("chunks_planned", rows.size()), null);
            tx(() -> stageChunks(doc, kb, rows, task, enrichment));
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
            for (int offset = 0; offset < indexed.size(); offset += INDEX_WINDOW_SIZE) {
                var window =
                        indexed.subList(
                                offset, Math.min(indexed.size(), offset + INDEX_WINDOW_SIZE));
                check(task, kb);
                List<VectorChunk> vectors =
                        policy.vector(kb)
                                ? embeddings.embedChunks(
                                        items(doc, window),
                                        kb.getEmbeddingModel(),
                                        vectorProperties.getDimension())
                                : List.of();
                final int written = offset + window.size();
                tx(
                        () -> {
                            check(task, kb);
                            if (!vectors.isEmpty())
                                vectorStoreService.indexDocumentChunks(
                                        kb.getCollectionName(), doc.getId(), vectors);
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
            tx(() -> publish(doc, kb, rows, task, extraction));
            syncTermExpansionTables(doc, kb, rows);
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
            c.setContentHash(cn.hutool.crypto.SecureUtil.sha256(clean));
            c.setCharCount(clean.codePointCount(0, clean.length()));
            c.setTokenCount(Math.max(1, clean.length() / 2));
            c.buildIndexContent(docName);
        }
    }

    private void stageChunks(
            KnowledgeDocumentDO doc,
            KnowledgeBaseDO kb,
            List<KnowledgeChunkDO> rows,
            KnowledgeDocumentChunkLogDO task,
            ChunkEnrichmentProperties enrichment) {
        check(task, kb);
        long start = System.nanoTime();
        storage.retire(doc.getId());
        long bytes = 0;
        for (int i = 0; i < rows.size(); i += INDEX_WINDOW_SIZE)
            bytes +=
                    storage.estimate(
                            rows.subList(i, Math.min(rows.size(), i + INDEX_WINDOW_SIZE)),
                            policy.vector(kb),
                            policy.keyword(kb),
                            vectorProperties.getDimension());
        storage.reserve(kb, doc.getId(), task.getTaskVersion(), "source", bytes);
        vectorStoreService.deleteDocumentVectors(kb.getCollectionName(), doc.getId());
        chunkMapper.delete(
                Wrappers.lambdaQuery(KnowledgeChunkDO.class)
                        .eq(KnowledgeChunkDO::getDocId, doc.getId()));
        postprocessing.retireDocument(doc.getId());
        for (var c : rows) chunkMapper.insert(c);
        jdbc.update(
                "UPDATE t_knowledge_document SET pending_subtasks_count=0,processing_errors='[]',summary=NULL,summary_profile=NULL,processing_config=?::jsonb WHERE id=?",
                stages.encode(
                        Map.of(
                                "enrichment",
                                enrichment,
                                "vector",
                                policy.vector(kb),
                                "keyword",
                                policy.keyword(kb),
                                "embeddingModel",
                                Objects.requireNonNullElse(kb.getEmbeddingModel(), ""))),
                doc.getId());
        graphSyncService.deleteDocument(doc.getId());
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
            DocumentExtraction extraction) {
        check(task, kb);
        jdbc.update(
                "UPDATE t_knowledge_chunk SET published=TRUE WHERE doc_id=? AND parse_version=? AND deleted=0",
                doc.getId(),
                task.getTaskVersion());
        storage.commit(doc.getId(), task.getTaskVersion(), "source");
        int count =
                (int) rows.stream().filter(c -> !"parent_text".equals(c.getChunkType())).count();
        task.setChunkCount(count);
        task.setStage("multimodal");
        documentMapper.update(
                Wrappers.lambdaUpdate(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getId, doc.getId())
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
        taskService.publishSource(task, doc);
        taskService.recordProgress(task);
        stages.record(task, "multimodal", "running", Map.of(), null);
        boolean pending = images.plan(doc, task, rows, extraction);
        if (pending) {
            jdbc.update(
                    "UPDATE t_knowledge_document_chunk_log SET deadline=GREATEST(deadline,CURRENT_TIMESTAMP+interval '6 hours') WHERE id=?",
                    task.getId());
        } else {
            stages.record(task, "multimodal", "skipped", Map.of("images", 0), null);
            postprocessing.plan(doc, task);
        }
    }

    /** Best-effort post-publish update for Table 1 (term embeddings) and Table 2 (auto synonyms). */
    private void syncTermExpansionTables(
            KnowledgeDocumentDO doc, KnowledgeBaseDO kb, List<KnowledgeChunkDO> rows) {
        if (termEmbeddings != null && policy.vector(kb)) {
            try {
                termEmbeddings.indexDocumentTerms(doc, kb, rows);
            } catch (RuntimeException ignored) {
                // Best-effort: term-embedding sync must never fail document publication.
            }
        }
        if (autoTermMappings != null) {
            try {
                autoTermMappings.extractAndUpsertFromDocument(doc, rows);
            } catch (RuntimeException ignored) {
                // Best-effort: auto alias extraction must never fail document publication.
            }
        }
    }

    private List<ChunkEmbeddingService.ChunkItem> items(
            KnowledgeDocumentDO doc, List<KnowledgeChunkDO> rows) {
        return rows.stream()
                .map(
                        c ->
                                new ChunkEmbeddingService.ChunkItem(
                                        c.getId(),
                                        c.getChunkIndex(),
                                        c.getContent(),
                                        Map.of(
                                                "doc_id",
                                                doc.getId(),
                                                "kb_id",
                                                doc.getKbId(),
                                                "parse_version",
                                                Objects.requireNonNullElse(
                                                        doc.getChunkVersion(), 0L),
                                                "chunk_type",
                                                c.getChunkType()),
                                        c.embeddingContent()))
                .toList();
    }

    private void check(KnowledgeDocumentChunkLogDO task, KnowledgeBaseDO expected) {
        taskService.requireRunning(task);
        var actual = knowledgeBaseMapper.selectById(expected.getId());
        if (actual == null
                || !Objects.equals(actual.getEmbeddingModel(), expected.getEmbeddingModel())
                || !Objects.equals(actual.getCollectionName(), expected.getCollectionName())
                || policy.vector(actual) != policy.vector(expected)
                || policy.keyword(actual) != policy.keyword(expected)
                || !Objects.equals(actual.getEnrichmentConfig(), expected.getEnrichmentConfig()))
            throw new IllegalStateException("知识库配置已变化，本次索引结果未发布");
    }

    private void tx(Runnable action) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> action.run());
    }

    public void rollback(String doc, long version) {
        tx(
                () -> {
                    jdbc.update(
                            "DELETE FROM t_knowledge_vector WHERE id IN (SELECT id FROM t_knowledge_chunk WHERE doc_id=? AND parse_version=? AND published=FALSE)",
                            doc,
                            version);
                    jdbc.update(
                            "DELETE FROM t_knowledge_chunk WHERE doc_id=? AND parse_version=? AND published=FALSE",
                            doc,
                            version);
                    storage.release(doc, version, "source");
                });
    }

    @Scheduled(fixedDelayString = "${rag.document.index-cleanup-ms:60000}")
    public void recoverStaged() {
        var attempts =
                jdbc.queryForList(
                        "SELECT DISTINCT c.doc_id,c.parse_version FROM t_knowledge_chunk c LEFT JOIN t_knowledge_document d ON d.id=c.doc_id WHERE c.published=FALSE AND (d.id IS NULL OR d.deleted=1 OR d.status NOT IN ('running','finalizing') OR d.chunk_version<>c.parse_version)");
        for (var row : attempts)
            rollback((String) row.get("doc_id"), ((Number) row.get("parse_version")).longValue());
        jdbc.update(
                "DELETE FROM t_document_index_allocation a WHERE status='reserved' AND NOT EXISTS(SELECT 1 FROM t_knowledge_document d WHERE d.id=a.doc_id AND d.chunk_version=a.parse_version AND d.status IN ('running','finalizing') AND d.deleted=0 AND d.enabled=1)");
    }
}
