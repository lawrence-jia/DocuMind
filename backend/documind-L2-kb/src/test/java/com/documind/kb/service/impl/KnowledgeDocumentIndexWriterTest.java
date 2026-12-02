package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.hutool.crypto.SecureUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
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

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

class KnowledgeDocumentIndexWriterTest {

    private final KnowledgeDocumentMapper documents = mock(KnowledgeDocumentMapper.class);
    private final KnowledgeChunkMapper chunks = mock(KnowledgeChunkMapper.class);
    private final VectorStoreService vectors = mock(VectorStoreService.class);
    private final KnowledgeDocumentTaskService tasks = mock(KnowledgeDocumentTaskService.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final ImageEnrichmentService images = mock(ImageEnrichmentService.class);
    private final DocumentPostprocessingService post = mock(DocumentPostprocessingService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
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

    @BeforeAll
    static void initializeDocumentMapping() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                KnowledgeDocumentDO.class);
    }

    @BeforeEach
    void setup() {
        var json = new ObjectMapper();
        var tx = mock(PlatformTransactionManager.class);
        var config = new RagVectorProperties();
        config.setDimension(2);
        when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(tasks.requireRunning(task)).thenReturn(doc);
        when(bases.selectById("kb")).thenReturn(kb);
        when(jdbc.queryForList(contains("FOR UPDATE"), eq("doc")))
                .thenReturn(List.of(Map.of("published_parse_version", 1L, "chunk_version", 2L,
                        "status", "running", "deleted", 0, "enabled", 1)));
        when(jdbc.queryForObject(contains("SELECT count(*)"), eq(Long.class),
                eq("doc"), eq(2L), eq("source"))).thenReturn(0L);
        when(jdbc.queryForObject(contains("SELECT quota_bytes"), eq(Long.class), eq("default")))
                .thenReturn(0L);
        when(jdbc.queryForObject(contains("sum(bytes)"), eq(Long.class), eq("default")))
                .thenReturn(0L);
        previousVectors(Map.of());
        giveModelVectors();
        ReflectionTestUtils.setField(writer, "transactions", tx);
        ReflectionTestUtils.setField(writer, "jdbc", jdbc);
        ReflectionTestUtils.setField(writer, "vectorProperties", config);
        var policy = new IngestionPolicy(new ChunkEnrichmentProperties(), json);
        ReflectionTestUtils.setField(writer, "policy", policy);
        ReflectionTestUtils.setField(writer, "storage", new IndexStorageLedger(jdbc));
        ReflectionTestUtils.setField(writer, "stages", new IngestionStages(jdbc, json));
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
        verify(jdbc).update(startsWith("DELETE FROM t_knowledge_chunk WHERE doc_id=? AND parse_version=? AND published=FALSE"), eq("doc"), eq(2L));
        verify(jdbc).update(argThat(sql -> sql.startsWith("DELETE FROM t_knowledge_vector")
                && sql.contains("parse_version=? AND published=FALSE")), eq("doc"), eq(2L));
        verify(jdbc, never()).update(startsWith("DELETE FROM t_knowledge_chunk"), eq("doc"), eq(1L));
        verify(jdbc, never()).update(contains("DELETE FROM t_document_index_allocation WHERE doc_id=?"), eq("doc"), eq(1L));
        verify(vectors, never()).deleteDocumentVectors(anyString(), anyString());
        verifyNoInteractions(documents, post, images);
        assertEquals(1L, doc.getPublishedParseVersion());
    }

    @Test
    void quotaAccountsForCommittedVersionBeforeAnyCandidateWrites() {
        when(jdbc.queryForObject(contains("SELECT quota_bytes"), eq(Long.class), eq("default")))
                .thenReturn(1000L);
        when(jdbc.queryForObject(contains("sum(bytes)"), eq(Long.class), eq("default")))
                .thenReturn(900L);

        var error = assertThrows(ClientException.class,
                () -> writer.process(doc, kb, List.of(chunk("new", "body", "", 0)), task, extraction));

        assertEquals("工作区索引存储配额不足", error.getMessage());
        verifyNoInteractions(chunks, vectors, documents, model, post, images);
        verify(jdbc, never()).update(contains("DELETE FROM t_document_index_allocation WHERE doc_id=?"), eq("doc"), eq(1L));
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
        when(documents.selectList(any())).thenReturn(List.of(doc, prior));

        writer.process(doc, kb, List.of(chunk("new", "replacement body", "", 0)), task, extraction);

        @SuppressWarnings("unchecked")
        var writes = org.mockito.ArgumentCaptor
                .<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<KnowledgeDocumentDO>>captor();
        var ordered = inOrder(documents, events);
        ordered.verify(documents, times(2)).update(writes.capture());
        var publication = writes.getAllValues().get(1);
        for (String column : List.of("published_parse_version", "parse_fingerprint", "chunk_fingerprint",
                "index_fingerprint", "published_config"))
            assertTrue(publication.getSqlSet().contains(column), column);
        assertTrue(publication.getParamNameValuePairs().values().stream()
                .anyMatch(value -> value instanceof String text && text.contains("\"extractionId\":\"extraction\"")));
        var retirement = writes.getAllValues().get(0);
        assertEquals(scheduled, retirement.getSqlSet().contains("effective_to="));
        assertEquals(!scheduled, retirement.getSqlSet().contains("lifecycle_status="));
        assertTrue(retirement.getParamNameValuePairs().containsValue(scheduled ? handoff : "superseded"));
        ordered.verify(events).publishEvent(new KnowledgeDocumentServiceImpl.DocumentGovernanceChanged("space"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"未启用", "已过期"})
    void firstPublicationRejectsAnIneligibleSuccessor(String reason) {
        doc.setPublishedParseVersion(0L);
        doc.setEnabled(reason.equals("未启用") ? 0 : 1);
        doc.setLifecycleStatus("active");
        doc.setEffectiveTo(reason.equals("已过期") ? java.time.OffsetDateTime.now().minusMinutes(1) : null);
        doc.setSupersedesDocId("prior");
        when(documents.selectList(any())).thenReturn(List.of(doc));

        var error = assertThrows(com.documind.foundation.exceptions.ClientException.class, () ->
                writer.process(doc, kb, List.of(chunk("new", "replacement body", "", 0)), task, extraction));

        assertTrue(error.getMessage().contains(reason), error.getMessage());
        verify(documents, never()).update(any());
        verify(jdbc, never()).update(contains("SET published=TRUE"), anyString(), anyLong());
        verifyNoInteractions(events);
    }

    @Test
    void rollbackLocksAndRechecksTheServingVersion() {
        writer.rollback("doc", 1L);

        verify(jdbc).queryForList(contains("FOR UPDATE"), eq("doc"));
        verifyNoMoreInteractions(jdbc);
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
        when(jdbc.batchUpdate(contains("SELECT ?,?,?,?::jsonb,embedding"), anyList()))
                .thenReturn(new int[] {1, 1});

        writer.process(doc, kb, List.of(hit, context, renamed, duplicate), task, extraction);

        verify(model).embedBatch(List.of(context.embeddingContent(), renamed.embeddingContent()), "model");
        verify(vectors).indexDocumentChunks(eq("space"), eq("doc"), argThat(batch ->
                batch.stream().map(vector -> vector.chunkId()).toList().equals(List.of("context", "rename"))));
        verify(jdbc).batchUpdate(contains("SELECT ?,?,?,?::jsonb,embedding"), argThat((List<Object[]> rows) ->
                rows.size() == 2 && rows.get(0)[0].equals("hit") && rows.get(0)[4].equals("old-hit")
                        && rows.get(1)[0].equals("duplicate") && rows.get(1)[4].equals("context")));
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
        when(jdbc.query(contains("c.parse_version=d.published_parse_version"),
                org.mockito.ArgumentMatchers.<ResultSetExtractor<Map<String, String>>>any(),
                eq("space"), eq("doc"), eq("model"), anyString(), eq("2"), eq(2)))
                .thenReturn(new HashMap<>(hashes));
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
