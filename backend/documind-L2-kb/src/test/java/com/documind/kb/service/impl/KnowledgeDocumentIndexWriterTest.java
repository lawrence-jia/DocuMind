package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.hutool.crypto.SecureUtil;
import com.documind.doc.parser.DocumentExtraction;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.ingestion.IndexStorageLedger;
import com.documind.kb.ingestion.IngestionPolicy;
import com.documind.kb.ingestion.IngestionStages;
import com.documind.kb.multimodal.ImageEnrichmentService;
import com.documind.repository.embedding.ChunkEmbeddingService;
import com.documind.repository.embedding.EmbeddingClient;
import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.config.RagVectorProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockDataProvider;
import org.jooq.tools.jdbc.MockExecuteContext;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static com.documind.jooq.Tables.T_KNOWLEDGE_DOCUMENT;

class KnowledgeDocumentIndexWriterTest {

    private final KnowledgeDocumentMapper documents = mock(KnowledgeDocumentMapper.class);
    private final KnowledgeChunkMapper chunks = mock(KnowledgeChunkMapper.class);
    private final VectorStoreService vectors = mock(VectorStoreService.class);
    private final KnowledgeDocumentTaskService tasks = mock(KnowledgeDocumentTaskService.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final ImageEnrichmentService images = mock(ImageEnrichmentService.class);
    private final DocumentPostprocessingService post = mock(DocumentPostprocessingService.class);
    private final List<ExecutedQuery> executed = new ArrayList<>();
    private final AtomicLong quotaBytes = new AtomicLong(0L);
    private final AtomicLong usedBytes = new AtomicLong(0L);
    private final Map<String, String> prevVectors = new HashMap<>();
    private DSLContext dsl;
    private final EmbeddingService model = mock(EmbeddingService.class);
    private final KnowledgeDocumentIndexWriter writer =
            new KnowledgeDocumentIndexWriter(documents, chunks, vectors, tasks, bases, images);
    private final KnowledgeDocumentDO doc = KnowledgeDocumentDO.builder()
            .id("doc").kbId("kb").docName("Current title").chunkVersion(2L).publishedParseVersion(1L).build();
    private final KnowledgeBaseDO kb = KnowledgeBaseDO.builder()
            .id("kb").embeddingModel("model").collectionName("space").build();
    private final KnowledgeDocumentChunkLogDO task = KnowledgeDocumentChunkLogDO.builder()
            .id("task").docId("doc").taskVersion(2L).build();
    private final KnowledgeDocumentExtractionService.View extraction = new KnowledgeDocumentExtractionService.View(
            "extraction", new DocumentExtraction("body", "test", Map.of(), List.of(), List.of()));
    private final org.springframework.context.ApplicationEventPublisher events =
            mock(org.springframework.context.ApplicationEventPublisher.class);

    private record ExecutedQuery(String sql, Object[] bindings) {
        boolean hasBinding(Object value) {
            return bindings != null && Arrays.stream(bindings).anyMatch(b -> java.util.Objects.equals(b, value));
        }
    }

    @BeforeEach
    void setup() {
        executed.clear();
        quotaBytes.set(0L);
        usedBytes.set(0L);
        prevVectors.clear();

        MockDataProvider provider = (MockExecuteContext ctx) -> {
            String sql = ctx.sql();
            Object[] bindings = ctx.bindings();
            executed.add(new ExecutedQuery(sql, bindings));
            if (sql.contains("\"t_index_storage_scope\"")) {
                var f = DSL.field("quota_bytes", Long.class);
                var r = DSL.using(SQLDialect.POSTGRES).newResult(f);
                r.add(DSL.using(SQLDialect.POSTGRES).newRecord(f).values(quotaBytes.get()));
                return new MockResult[] {new MockResult(1, r)};
            }
            if (sql.contains("for update")) {
                var r = DSL.using(SQLDialect.POSTGRES).newResult(
                        T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION,
                        T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION,
                        T_KNOWLEDGE_DOCUMENT.STATUS,
                        T_KNOWLEDGE_DOCUMENT.ENABLED,
                        T_KNOWLEDGE_DOCUMENT.DELETED);
                r.add(DSL.using(SQLDialect.POSTGRES).newRecord(
                        T_KNOWLEDGE_DOCUMENT.PUBLISHED_PARSE_VERSION,
                        T_KNOWLEDGE_DOCUMENT.CHUNK_VERSION,
                        T_KNOWLEDGE_DOCUMENT.STATUS,
                        T_KNOWLEDGE_DOCUMENT.ENABLED,
                        T_KNOWLEDGE_DOCUMENT.DELETED)
                        .values(1L, 2L, "running", (short) 1, (short) 0));
                return new MockResult[] {new MockResult(1, r)};
            }
            if (sql.toLowerCase().contains("select count(*)")) {
                var f = DSL.field("count", Long.class);
                var r = DSL.using(SQLDialect.POSTGRES).newResult(f);
                r.add(DSL.using(SQLDialect.POSTGRES).newRecord(f).values(0L));
                return new MockResult[] {new MockResult(1, r)};
            }
            if (sql.toLowerCase().contains("sum(")) {
                var f = DSL.field("sum", Long.class);
                var r = DSL.using(SQLDialect.POSTGRES).newResult(f);
                r.add(DSL.using(SQLDialect.POSTGRES).newRecord(f).values(usedBytes.get()));
                return new MockResult[] {new MockResult(1, r)};
            }
            if (sql.contains("c.parse_version=d.published_parse_version")) {
                var hashField = DSL.field("input_hash", String.class);
                var idField = DSL.field("id", String.class);
                var r = DSL.using(SQLDialect.POSTGRES).newResult(hashField, idField);
                for (var entry : prevVectors.entrySet()) {
                    r.add(DSL.using(SQLDialect.POSTGRES).newRecord(hashField, idField)
                            .values(entry.getKey(), entry.getValue()));
                }
                return new MockResult[] {new MockResult(prevVectors.size(), r)};
            }
            if (ctx.batch()) {
                String[] batchSql = ctx.batchSQL();
                Object[][] batchBindings = ctx.batchBindings();
                int len = Math.max(batchSql == null ? 0 : batchSql.length, batchBindings == null ? 0 : batchBindings.length);
                MockResult[] results = new MockResult[len];
                for (int i = 0; i < len; i++) {
                    String qSql = batchSql != null && i < batchSql.length ? batchSql[i] : sql;
                    Object[] qBindings = batchBindings != null && i < batchBindings.length ? batchBindings[i] : bindings;
                    executed.add(new ExecutedQuery(qSql == null ? "" : qSql, qBindings));
                    results[i] = new MockResult(1, null);
                }
                return results;
            }
            return new MockResult[] {new MockResult(1, null)};
        };
        dsl = DSL.using(new MockConnection(provider), SQLDialect.POSTGRES);

        var json = new ObjectMapper();
        var tx = mock(PlatformTransactionManager.class);
        var config = new RagVectorProperties();
        config.setDimension(2);
        when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(tasks.requireRunning(task)).thenReturn(doc);
        when(bases.selectById("kb")).thenReturn(kb);
        giveModelVectors();
        ReflectionTestUtils.setField(writer, "transactions", tx);
        ReflectionTestUtils.setField(writer, "dsl", dsl);
        ReflectionTestUtils.setField(writer, "vectorProperties", config);
        var policy = new IngestionPolicy(new ChunkEnrichmentProperties(), json);
        ReflectionTestUtils.setField(writer, "policy", policy);
        ReflectionTestUtils.setField(writer, "storage", new IndexStorageLedger(dsl));
        ReflectionTestUtils.setField(writer, "stages", new IngestionStages(dsl, json));
        var registry = mock(EmbeddingModelRegistry.class);
        var client = mock(EmbeddingClient.class);
        var candidate = new AiModelProperties.ModelCandidate();
        candidate.setModel("provider-model");
        candidate.setUrl("http://localhost:11434");
        when(client.provider()).thenReturn("ollama");
        when(registry.resolve("model")).thenReturn(new EmbeddingModelRegistry.ResolvedModel(candidate, client));
        ReflectionTestUtils.setField(writer, "models", registry);
        var extractions = mock(KnowledgeDocumentExtractionService.class);
        when(extractions.inputs(any())).thenReturn(new KnowledgeDocumentExtractionService.ParseInputs(
                "source", "txt", "auto", "{}", "test", false));
        ReflectionTestUtils.setField(writer, "fingerprints", new DocumentConfigFingerprints(extractions,
                new com.documind.doc.chunk.blockaware.DocumentChunkingService(json), policy, json, bases, registry));
        ReflectionTestUtils.setField(writer, "events", events);
        ReflectionTestUtils.setField(writer, "embeddings", new ChunkEmbeddingService(model));
        ReflectionTestUtils.setField(writer, "postprocessing", post);
    }

    @Test
    void failureAfterFirstVectorWindowDiscardsOnlyUnpublishedCandidate() {
        var rows = IntStream.range(0, KnowledgeDocumentIndexWriter.INDEX_WINDOW_SIZE + 1)
                .mapToObj(i -> chunk("new-" + i, "body " + i, "heading", i)).toList();
        when(model.embedBatch(argThat(texts -> texts != null && texts.size() == 1), eq("model")))
                .thenThrow(new IllegalStateException("second window failed"));

        assertThrows(IllegalStateException.class, () -> writer.process(doc, kb, rows, task, extraction));

        verify(vectors).indexDocumentChunks(eq("space"), eq("doc"), argThat(batch -> batch.size() == 200));
        assertTrue(executed.stream().anyMatch(q ->
                q.sql().contains("delete from \"public\".\"t_knowledge_chunk\"")
                        && q.sql().contains("\"published\" = false")
                        && q.hasBinding("doc") && q.hasBinding(2L)));
        assertTrue(executed.stream().anyMatch(q ->
                q.sql().contains("delete from \"public\".\"t_knowledge_vector\"")
                        && q.sql().contains("\"published\" = false")
                        && q.hasBinding("doc") && q.hasBinding(2L)));
        assertFalse(executed.stream().anyMatch(q ->
                q.sql().contains("delete from \"public\".\"t_knowledge_chunk\"") && q.hasBinding("doc") && q.hasBinding(1L)));
        assertFalse(executed.stream().anyMatch(q ->
                q.sql().contains("delete from \"public\".\"t_document_index_allocation\"")
                        && q.hasBinding("doc") && q.hasBinding(1L)));
        verify(vectors, never()).deleteDocumentVectors(anyString(), anyString());
        verifyNoInteractions(documents, post, images);
        assertEquals(1L, doc.getPublishedParseVersion());
    }

    @Test
    void quotaAccountsForCommittedVersionBeforeAnyCandidateWrites() {
        quotaBytes.set(1000L);
        usedBytes.set(900L);

        var error = assertThrows(ClientException.class,
                () -> writer.process(doc, kb, List.of(chunk("new", "body", "", 0)), task, extraction));

        assertEquals("工作区索引存储配额不足", error.getMessage());
        verifyNoInteractions(chunks, vectors, documents, model, post, images);
        assertFalse(executed.stream().anyMatch(q ->
                q.sql().contains("DELETE FROM t_document_index_allocation WHERE doc_id=?")
                        && q.hasBinding("doc") && q.hasBinding(1L)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void replacementPublishesItsFingerprintsTogetherWithPredecessorHandoff(boolean scheduled) {
        doc.setPublishedParseVersion(0L);
        doc.setEnabled(1);
        doc.setLifecycleStatus("active");
        doc.setDocFamilyId("family");
        doc.setSupersedesDocId("prior");
        var handoff = scheduled ? java.time.OffsetDateTime.now().plusDays(2) : null;
        doc.setEffectiveFrom(handoff);
        var prior = KnowledgeDocumentDO.builder().id("prior").kbId("kb").lifecycleStatus("active")
                .enabled(1).publishedParseVersion(1L).docFamilyId("family")
                .effectiveTo(java.time.OffsetDateTime.now().plusDays(3)).build();
        when(documents.listByIdsForUpdate(anyList())).thenReturn(List.of(doc, prior));

        writer.process(doc, kb, List.of(chunk("new", "replacement body", "", 0)), task, extraction);

        assertTrue(executed.stream().anyMatch(q ->
                q.sql().contains("update \"public\".\"t_knowledge_document\"")
                        && q.sql().contains("\"published_parse_version\"")
                        && q.sql().contains("\"parse_fingerprint\"")
                        && q.sql().contains("\"chunk_fingerprint\"")
                        && q.sql().contains("\"index_fingerprint\"")
                        && q.sql().contains("\"published_config\"")
                        && Arrays.stream(q.bindings()).anyMatch(b -> String.valueOf(b).contains("\"extractionId\":\"extraction\""))));
        if (scheduled) {
            verify(documents).updateEffectiveTo(eq("prior"), eq(handoff), any(), any());
        } else {
            verify(documents).updateLifecycleStatus(eq("prior"), eq("superseded"), any(), any());
        }
        verify(events).publishEvent(new KnowledgeDocumentServiceImpl.DocumentGovernanceChanged("space"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"未启用", "已过期"})
    void firstPublicationRejectsAnIneligibleSuccessor(String reason) {
        doc.setPublishedParseVersion(0L);
        doc.setEnabled(reason.equals("未启用") ? 0 : 1);
        doc.setLifecycleStatus("active");
        doc.setEffectiveTo(reason.equals("已过期") ? java.time.OffsetDateTime.now().minusMinutes(1) : null);
        doc.setSupersedesDocId("prior");
        when(documents.listByIdsForUpdate(anyList())).thenReturn(List.of(doc));

        var error = assertThrows(com.documind.foundation.exceptions.ClientException.class, () ->
                writer.process(doc, kb, List.of(chunk("new", "replacement body", "", 0)), task, extraction));

        assertTrue(error.getMessage().contains(reason), error.getMessage());
        verify(documents, never()).updateEffectiveTo(any(), any(), any(), any());
        verify(documents, never()).updateLifecycleStatus(any(), any(), any(), any());
        assertFalse(executed.stream().anyMatch(q -> q.sql().contains("SET published=TRUE")));
        verifyNoInteractions(events);
    }

    @Test
    void rollbackLocksAndRechecksTheServingVersion() {
        executed.clear();
        writer.rollback("doc", 1L);

        assertEquals(1, executed.size());
        assertTrue(executed.get(0).sql().contains("for update"));
        assertTrue(executed.get(0).hasBinding("doc"));
    }

    @Test
    void reusesMatchingInputAndDeduplicatesNewInputButEmbedsTitleAndContextChanges() {
        var hit = chunk("hit", "same", "heading", 0);
        var context = chunk("context", "same", "new heading", 1);
        var renamed = chunk("rename", "unchanged body", "", 2);
        var duplicate = chunk("duplicate", "same", "new heading", 3);
        previousVectors(Map.of(
                hashFor(hit, "Current title"), "old-hit",
                hashFor(renamed, "Former title"), "old-name"));

        writer.process(doc, kb, List.of(hit, context, renamed, duplicate), task, extraction);

        verify(model).embedBatch(List.of(context.embeddingContent(), renamed.embeddingContent()), "model");
        verify(vectors).indexDocumentChunks(eq("space"), eq("doc"), argThat(batch ->
                batch.stream().map(vector -> vector.chunkId()).toList().equals(List.of("context", "rename"))));
        List<ExecutedQuery> copyQueries = executed.stream()
                .filter(q -> q.sql().contains("t_knowledge_vector") && q.sql().contains("embedding"))
                .toList();
        assertTrue(copyQueries.stream().anyMatch(q ->
                (q.hasBinding("hit") || q.sql().contains("'hit'"))
                        && (q.hasBinding("old-hit") || q.sql().contains("'old-hit'"))));
        assertTrue(copyQueries.stream().anyMatch(q ->
                (q.hasBinding("duplicate") || q.sql().contains("'duplicate'"))
                        && (q.hasBinding("context") || q.sql().contains("'context'"))));
        verify(post).retireVersion("doc", 1L);
        verify(images).retireVersion("doc", 1L);
    }

    private void giveModelVectors() {
        when(model.embedBatch(anyList(), eq("model"))).thenAnswer(call -> {
            List<String> inputs = call.getArgument(0);
            return inputs.stream().map(input -> List.of(1f, 0f)).toList();
        });
    }

    private void previousVectors(Map<String, String> hashes) {
        prevVectors.clear();
        prevVectors.putAll(hashes);
    }

    private static KnowledgeChunkDO chunk(String id, String body, String heading, int index) {
        return KnowledgeChunkDO.builder().id(id).docId("doc").kbId("kb").chunkType("text")
                .content(body).contextHeader(heading).chunkIndex(index).enabled(1).build();
    }

    private static String hashFor(KnowledgeChunkDO chunk, String title) {
        chunk.buildIndexContent(title);
        return SecureUtil.sha256(chunk.embeddingContent());
    }
}
