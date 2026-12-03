package com.documind.kb.service.impl;

import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.doc.parser.DocumentExtractor;
import com.documind.doc.parser.DocumentExtraction;
import com.documind.foundation.constants.BizChangeLogContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.controller.dto.*;
import com.documind.kb.dao.entity.*;
import com.documind.kb.dao.mapper.*;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.service.KnowledgeChunkService;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.vector.VectorStoreService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 算法与业务入口共用配置；任务生命周期/原子发布另由真实 PostgreSQL 测试验证。 */
@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentChunkingTest {
    @Mock BizChangeLogContext audit;
    @Mock org.springframework.context.ApplicationEventPublisher events;
    @Mock org.springframework.transaction.PlatformTransactionManager transactions;
    @Mock com.documind.foundation.mq.producer.MessageQueueProducer messageQueueProducer;
    @Mock com.documind.kb.schedule.KnowledgeFileCleanupService fileCleanup;
    @Mock com.documind.kb.dao.mapper.DocumentImageTaskMapper imageTasks;
    @Mock KnowledgeBaseMapper knowledgeBaseMapper;
    @Mock KnowledgeDocumentMapper documentMapper;
    @Mock KnowledgeChunkMapper knowledgeChunkMapper;
    @Mock KnowledgeDocumentChunkLogMapper chunkLogMapper;
    @Mock KnowledgeChunkService chunkService;
    @Mock FileStorageService fileStorageService;
    @Mock DocumentExtractor documentExtractor;
    @Mock KnowledgeDocumentExtractionService extractionService;
    @Mock DocumentConfigFingerprints fingerprints;
    @Mock DocumentPostprocessingService postprocessing;
    @Spy ObjectMapper json = new ObjectMapper();
    @Mock VectorStoreService vectorStoreService;
    @Mock KnowledgeDocumentIndexWriter indexWriter;
    @Mock KnowledgeDocumentTaskService taskService;
    @Spy DocumentChunkingService documentChunkingService = new DocumentChunkingService(new ObjectMapper());
    @Spy KnowledgeDocumentScheduleService documentScheduleService = new KnowledgeDocumentScheduleService(
            mock(KnowledgeDocumentScheduleMapper.class), new com.documind.kb.config.KnowledgeScheduleProperties());
    @InjectMocks KnowledgeDocumentServiceImpl documents;

    private final KnowledgeDocumentChunkEvent event = KnowledgeDocumentChunkEvent.builder()
            .docId("doc").kbId("kb").taskId("task").taskVersion(1L).operator("tester").build();

    @org.junit.jupiter.api.BeforeAll
    static void initializeMybatisMetadata() {
        var assistant = new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), "kb03-test");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, KnowledgeDocumentDO.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, KnowledgeChunkDO.class);
    }

    private KnowledgeDocumentDO document(String config) {
        return KnowledgeDocumentDO.builder().id("doc").kbId("kb").enabled(1).processMode("chunk")
                .docName("test.txt").fileUrl("file").chunkStrategy("fixed_size").chunkConfig(config).build();
    }

    private void claim(String config) {
        var task = KnowledgeDocumentChunkLogDO.builder().id("task").docId("doc").taskVersion(1L)
                .status("running").startTime(new Date()).build();
        when(taskService.claim(event)).thenReturn(new KnowledgeDocumentTaskService.Claim(document(config), task));
    }
    private KnowledgeDocumentExtractionService.View extraction(String text) {
        return new KnowledgeDocumentExtractionService.View("extraction", new DocumentExtraction(text,"simple",Map.of(),List.of(),List.of()));
    }
    private void knowledgeBaseExists() {
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder()
                .id("kb").collectionName("space").embeddingModel("test-model").build());
    }

    @Test void governanceUpdateSupersedesInPlaceWithoutChunkingOrEmbedding() {
        var target = document("{}");
        target.setPublishedParseVersion(9L);
        var predecessor = KnowledgeDocumentDO.builder().id("previous").kbId("kb").docFamilyId("family")
                .enabled(1).lifecycleStatus("active").publishedParseVersion(3L).build();
        when(documentMapper.selectList(any())).thenReturn(List.of(target, predecessor));
        when(knowledgeChunkMapper.exists(any())).thenReturn(true);
        knowledgeBaseExists();
        var from = java.time.OffsetDateTime.now().minusHours(1);

        documents.updateGovernance("doc", new KnowledgeDocumentGovernanceRequest(
                "family", "2026.12", "previous", "active", from, from.plusDays(1), 1));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<KnowledgeDocumentDO>> writes =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(documentMapper, times(2)).update(writes.capture());
        var metadata = writes.getAllValues().get(0);
        assertTrue(metadata.getSqlSet().contains("lifecycle_status="));
        assertTrue(metadata.getSqlSet().contains("effective_from="));
        assertTrue(metadata.getSqlSet().contains("authority_tier="));
        assertFalse(metadata.getSqlSet().contains("doc_name"));
        assertFalse(metadata.getSqlSet().contains("published_parse_version"));
        var supersession = writes.getAllValues().get(1);
        assertTrue(supersession.getSqlSet().contains("lifecycle_status="));
        assertTrue(supersession.getSqlSegment().contains("id ="));
        assertTrue(supersession.getParamNameValuePairs().containsValue("previous"));
        assertTrue(supersession.getParamNameValuePairs().containsValue("superseded"));
        verify(events).publishEvent(new KnowledgeDocumentServiceImpl.DocumentGovernanceChanged("space"));
        verifyNoInteractions(documentChunkingService, chunkService, extractionService, postprocessing,
                indexWriter, vectorStoreService, taskService, messageQueueProducer);
    }

    @Test void governanceUpdateRejectsCrossKnowledgeBaseSupersession() {
        when(documentMapper.selectList(any())).thenReturn(List.of(document("{}"),
                KnowledgeDocumentDO.builder().id("previous").kbId("another-kb").enabled(1).build()));

        assertThrows(ClientException.class, () -> documents.updateGovernance("doc",
                new KnowledgeDocumentGovernanceRequest(null, null, "previous", "active", null, null, 2)));

        verify(documentMapper, never()).update(any());
        verifyNoInteractions(events, indexWriter);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void futureGovernanceHandoffPreservesActivePredecessorAndNeverExtendsItsWindow(boolean shorten) {
        var target = document("{}");
        target.setPublishedParseVersion(9L);
        var handoff = java.time.OffsetDateTime.now().plusDays(2);
        var predecessor = KnowledgeDocumentDO.builder().id("previous").kbId("kb")
                .enabled(1).lifecycleStatus("active").publishedParseVersion(3L)
                .effectiveTo(shorten ? null : handoff.minusDays(1)).build();
        when(documentMapper.selectList(any())).thenReturn(List.of(target, predecessor));
        when(knowledgeChunkMapper.exists(any())).thenReturn(true);
        knowledgeBaseExists();

        documents.updateGovernance("doc", new KnowledgeDocumentGovernanceRequest(
                null, null, "previous", "active", handoff, null, 2));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<KnowledgeDocumentDO>> writes =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(documentMapper, times(shorten ? 2 : 1)).update(writes.capture());
        if (shorten) {
            var predecessorUpdate = writes.getAllValues().get(1);
            assertTrue(predecessorUpdate.getSqlSet().contains("effective_to="));
            assertFalse(predecessorUpdate.getSqlSet().contains("lifecycle_status="));
            assertTrue(predecessorUpdate.getSqlSegment().contains("id ="));
            assertTrue(predecessorUpdate.getParamNameValuePairs().containsValue("previous"));
            assertTrue(predecessorUpdate.getParamNameValuePairs().containsValue(handoff));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"未启用", "已过期", "必须为 active"})
    void governanceRejectsAnIneligibleSuccessor(String reason) {
        var target = document("{}");
        target.setPublishedParseVersion(9L);
        if (reason.equals("未启用")) target.setEnabled(0);
        var predecessor = KnowledgeDocumentDO.builder().id("previous").kbId("kb")
                .enabled(1).lifecycleStatus("active").publishedParseVersion(3L).build();
        when(documentMapper.selectList(any())).thenReturn(List.of(target, predecessor));
        var expires = reason.equals("已过期") ? java.time.OffsetDateTime.now().minusMinutes(1) : null;
        var status = reason.equals("必须为 active") ? "archived" : "active";

        var error = assertThrows(ClientException.class, () -> documents.updateGovernance("doc",
                new KnowledgeDocumentGovernanceRequest(null, null, "previous", status, null, expires, 2)));

        assertTrue(error.getMessage().contains(reason), error.getMessage());
        verify(documentMapper, never()).update(any());
        verifyNoInteractions(events, indexWriter);
    }

    @Test void workerUsesConfiguredWindowsAndPreallocatedIds() throws Exception {
        knowledgeBaseExists();
        claim("{\"chunkSize\":4,\"overlapSize\":1}");

        when(extractionService.extract(any(), eq(false))).thenReturn(extraction("abcdefghij"));

        assertTrue(documents.executeChunk(event));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkDO>> prepared = ArgumentCaptor.forClass(List.class);
        verify(indexWriter).process(any(), any(), prepared.capture(), any(),any());
        assertEquals(List.of("abcd", "defg", "ghij"), prepared.getValue().stream().map(KnowledgeChunkDO::getContent).toList());
        assertTrue(prepared.getValue().stream().allMatch(c -> c.getId() != null));
    }
    @Test void parentChildPreparationCarriesOffsetsAndParentLinks() {
        knowledgeBaseExists();
        var doc=document("{\"enableParentChild\":true,\"parentChunkSize\":800,\"childChunkSize\":120}");doc.setChunkStrategy("auto");doc.setChunkVersion(1L);
        var task=KnowledgeDocumentChunkLogDO.builder().id("task").docId("doc").taskVersion(1L).status("running").startTime(new Date()).build();
        when(taskService.claim(event)).thenReturn(new KnowledgeDocumentTaskService.Claim(doc,task));

        when(extractionService.extract(any(),eq(false))).thenReturn(extraction("# Manual\n\n## A\n"+"Source 中文😀 sentence。".repeat(100)+"\n## B\n"+"More content。".repeat(100)));

        assertTrue(documents.executeChunk(event));
        ArgumentCaptor<List<KnowledgeChunkDO>> rows=ArgumentCaptor.forClass(List.class);verify(indexWriter).process(any(),any(),rows.capture(),any(),any());
        var parents=rows.getValue().stream().filter(c->"parent_text".equals(c.getChunkType())).toList();var children=rows.getValue().stream().filter(c->"text".equals(c.getChunkType())).toList();assertFalse(parents.isEmpty());assertFalse(children.isEmpty());assertTrue(children.stream().anyMatch(c->c.getParentChunkId()!=null));
        assertTrue(parents.stream().allMatch(c -> c.getStartOffset() != null));assertTrue(children.stream().allMatch(c->c.getParentChunkId()!=null));
        assertTrue(doc.getChunkingDiagnostics().contains("selectedTier"));
    }
    @Test void malformedConfigurationFailsBeforePublication() {
        knowledgeBaseExists(); claim("{");
        assertFalse(documents.executeChunk(event));
        verify(taskService).fail(eq(event), contains("JSON"), any());
        verifyNoInteractions(indexWriter, fileStorageService);
    }
    @Test void emptyDocumentFailsBeforePublication() throws Exception {
        knowledgeBaseExists(); claim("{}");
        when(extractionService.extract(any(), eq(false))).thenReturn(extraction(" \n "));
        assertFalse(documents.executeChunk(event));
        verifyNoInteractions(indexWriter);
        verify(taskService).fail(eq(event), contains("正文"), any());
    }
    @Test void missingKnowledgeBaseFailsInsteadOfSkippingIndexing() {
        claim("{}");
        assertFalse(documents.executeChunk(event));
        verify(taskService).fail(eq(event), contains("知识库不存在"), any());
        verifyNoInteractions(indexWriter, fileStorageService);
    }
    @Test void missingCollectionFailsInsteadOfReportingSuccess() {
        claim("{}");
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").build());
        assertFalse(documents.executeChunk(event));
        verify(taskService).fail(eq(event), contains("向量空间"), any());
        verifyNoInteractions(indexWriter, fileStorageService);
    }
    @Test void updateKeepsExplicitZeroOverlapAndNormalizesPartialConfiguration() {
        when(documentMapper.selectOne(any())).thenReturn(document("{}"));
        var request = new KnowledgeDocumentUpdateRequest(); request.setChunkConfig("{\"overlapSize\":0}");
        documents.update("doc", request);
        ArgumentCaptor<KnowledgeDocumentDO> saved = ArgumentCaptor.forClass(KnowledgeDocumentDO.class);
        verify(documentScheduleService).sync(any(), saved.capture());
        var actual = documentChunkingService.resolve(saved.getValue().getChunkStrategy(), saved.getValue().getChunkConfig());
        assertEquals(0, actual.options().toConfigMap().get("overlapSize"));
        assertEquals(512, actual.options().toConfigMap().get("chunkSize"));
    }
    @Test void invalidUpdateDoesNotWriteConfiguration() {
        when(documentMapper.selectOne(any())).thenReturn(document("{}"));
        var request = new KnowledgeDocumentUpdateRequest(); request.setChunkConfig("{\"chunkSize\":10,\"overlapSize\":10}");
        assertThrows(ClientException.class, () -> documents.update("doc", request));
        verify(documentMapper, never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }
    @Test void legacyPipelineCanBeReplacedBySavingChunkConfiguration() {
        var doc = document("{}"); doc.setProcessMode("pipeline");
        when(documentMapper.selectById("doc")).thenReturn(doc);
        assertThrows(ClientException.class, () -> documents.startChunk("doc"));

        when(documentMapper.selectOne(any())).thenReturn(doc);
        assertThrows(ClientException.class, () -> documents.update("doc", new KnowledgeDocumentUpdateRequest()));
        var request = new KnowledgeDocumentUpdateRequest();
        request.setChunkConfig("{\"chunkSize\":512,\"overlapSize\":128}");
        documents.update("doc", request);

        var saved = ArgumentCaptor.forClass(KnowledgeDocumentDO.class);
        verify(documentScheduleService).sync(any(), saved.capture());
        assertEquals("chunk", saved.getValue().getProcessMode());
    }
    @Test void uploadRejectsBadConfigurationBeforeUploadingFile() {
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").build());
        var request = new KnowledgeDocumentUploadDTO(); request.setSourceType("file"); request.setChunkStrategy("unknown");
        assertThrows(ClientException.class, () -> documents.upload("kb", request, null));
        verifyNoInteractions(fileStorageService);
        verify(documentMapper, never()).insert(any(KnowledgeDocumentDO.class));
    }
    @Test void refreshUsesCandidateFileAndNormalizesTypeBeforeAtomicPublication() throws Exception {
        knowledgeBaseExists(); claim("{}");
        when(extractionService.extract(any(),eq(false))).thenReturn(extraction("refreshed text"));

        var stored=com.documind.repository.storage.dto.StoredFileDTO.builder().url("space/refresh-task")
                .originalFilename("new.txt").detectedType("text/plain").size(14L).build();
        assertTrue(documents.executeRefresh(event,stored));
        var snapshot=ArgumentCaptor.forClass(KnowledgeDocumentDO.class);
        verify(indexWriter).process(snapshot.capture(),any(),anyList(),any(),any());
        assertEquals("space/refresh-task",snapshot.getValue().getFileUrl());
        assertEquals("new.txt",snapshot.getValue().getDocName()); assertEquals("txt",snapshot.getValue().getFileType());
        verify(documentMapper,never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }
    @Test void refreshParseFailureDoesNotPublishCandidateMetadataOrIndex() throws Exception {
        knowledgeBaseExists(); claim("{}");
        when(extractionService.extract(any(),eq(false))).thenThrow(new IllegalStateException("parse failed"));
        var stored=com.documind.repository.storage.dto.StoredFileDTO.builder().url("space/refresh-task")
                .originalFilename("new.txt").detectedType("text/plain").size(14L).build();
        assertFalse(documents.executeRefresh(event,stored));
        verify(taskService).fail(eq(event),contains("parse failed"),any()); verifyNoInteractions(indexWriter);
        verify(documentMapper,never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void uploadReportsExactDuplicateAndAcceptsExplicitReplacement(boolean replace) throws Exception {
        var kb=KnowledgeBaseDO.builder().id("kb").collectionName("space").embeddingModel("model").initStatus("ready").build();
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(kb);when(knowledgeBaseMapper.selectOne(any())).thenReturn(kb);
        when(documentExtractor.normalizeEngine(any())).thenReturn("auto");when(documentExtractor.normalizeConfig(any())).thenReturn("{}");
        when(documentExtractor.detectSupportedType(any(),eq("a.txt"),eq("auto"))).thenReturn("text/plain");
        when(fileCleanup.stageUpload(anyString(),eq("space"))).thenReturn("staged");
        when(fileStorageService.uploadAtKey(eq("staged"),any(),eq(4L),eq("a.txt"),eq("text/plain"))).thenAnswer(call -> {
            InputStream body = call.getArgument(1);
            ByteArrayOutputStream stored = new ByteArrayOutputStream();
            body.transferTo(stored);
            assertArrayEquals("data".getBytes(StandardCharsets.UTF_8), stored.toByteArray());
            return com.documind.repository.storage.dto.StoredFileDTO.builder()
                    .url("staged").originalFilename("a.txt").detectedType("txt").size(4L).build();
        });
        when(taskService.prepare(any(KnowledgeDocumentDO.class),anyString())).thenAnswer(call->{KnowledgeDocumentDO doc=call.getArgument(0);return KnowledgeDocumentChunkEvent.builder().docId(doc.getId()).kbId("kb").taskId("automatic-task").taskVersion(1L).operator("tester").build();});
        org.springframework.test.util.ReflectionTestUtils.setField(documents,"chunkTopic","upload-test");
        doAnswer(call->{java.util.function.Consumer<Object> action=call.getArgument(4);action.accept(null);return null;}).when(messageQueueProducer).sendInTransaction(eq("upload-test"),anyString(),anyString(),any(),any());
        var predecessor = document("{}");
        predecessor.setId("existing");
        predecessor.setDocFamilyId("original-family");
        predecessor.setLifecycleStatus("active");
        predecessor.setPublishedParseVersion(3L);
        when(documentMapper.selectList(any())).thenReturn(List.of(predecessor));
        if (replace) when(documentMapper.lockCurrent("existing")).thenReturn(predecessor);
        com.documind.foundation.context.UserContext.set(com.documind.foundation.context.LoginUser.builder().userId("u").username("tester").build());
        try {
            var request=new KnowledgeDocumentUploadDTO();request.setSourceType("file");
            if (replace) request.setSupersedesDocId("existing");
            var result=documents.upload("kb",request,new org.springframework.mock.web.MockMultipartFile("file","a.txt","text/plain","data".getBytes()));
            assertEquals("running",result.getStatus());
            assertEquals("existing", result.getDuplicateOfDocId());
            assertEquals(replace ? "original-family" : result.getId(), result.getDocFamilyId());
            assertEquals(replace ? "existing" : null, result.getSupersedesDocId());
            verify(documentMapper, never()).update(any());
            var order=inOrder(fileStorageService,messageQueueProducer,documentMapper,taskService);
            order.verify(fileStorageService).uploadAtKey(eq("staged"),any(),eq(4L),eq("a.txt"),anyString());
            order.verify(messageQueueProducer).sendInTransaction(eq("upload-test"),eq("automatic-task"),anyString(),any(),any());
            order.verify(documentMapper).insert(argThat((KnowledgeDocumentDO doc) -> cn.hutool.crypto.SecureUtil.sha256("data").equals(doc.getFileHash())));order.verify(taskService).accept(any(KnowledgeDocumentChunkEvent.class));
            verifyNoInteractions(extractionService,indexWriter);
        } finally {com.documind.foundation.context.UserContext.clear();}
    }

    @Test void staleListFiltersByStageAndReprocessRejectsSkippingStalePrerequisites() {
        var base = KnowledgeBaseDO.builder().id("kb").initStatus("ready").build();
        var doc = document("{}");
        doc.setLifecycleStatus("active");
        doc.setPublishedParseVersion(2L);
        doc.setParseFingerprint("parse-hash");
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(base);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc));
        when(documentMapper.selectById("doc")).thenReturn(doc);
        when(fingerprints.target(doc, base, null)).thenReturn(new DocumentConfigFingerprints.Snapshot(
                "parse-hash", "chunk-hash", "index-hash", "{}"));
        assertEquals(List.of(), documents.staleDocuments("kb", "index"));
        assertEquals("chunk", documents.staleDocuments("kb", "chunk").get(0).stage());
        assertThrows(ClientException.class, () -> documents.reprocess("doc", "index"));
        verifyNoInteractions(messageQueueProducer);
        when(taskService.prepare(eq(doc), nullable(String.class))).thenReturn(event);
        assertEquals(new com.documind.kb.service.KnowledgeDocumentService.ReprocessTask("task", "chunk"),
                documents.reprocess("doc", null));
        assertEquals("chunk", event.getReprocessStage());
        verify(messageQueueProducer).sendInTransaction(isNull(), eq("task"), anyString(), eq(event), any());
        doThrow(new ClientException("不能更换 Embedding 模型")).when(fingerprints).requireSameEmbeddingModel(doc, base);
        assertThrows(ClientException.class, () -> documents.reprocess("doc", "chunk"));
        verifyNoMoreInteractions(messageQueueProducer);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"parse", "chunk", "index"})
    void targetedTaskResumesAtTheRequestedStage(String stage) {
        var base = KnowledgeBaseDO.builder().id("kb").collectionName("space").build();
        var doc = document("{\"chunkSize\":5,\"overlapSize\":0}");
        doc.setLifecycleStatus("active");
        doc.setPublishedParseVersion(1L);
        doc.setChunkVersion(2L);
        doc.setParseFingerprint("parse-hash");
        doc.setChunkFingerprint("chunk-hash");
        doc.setIndexFingerprint("index-hash");
        var task = KnowledgeDocumentChunkLogDO.builder().reprocessStage(stage).build();
        var extraction = extraction("abcdefghij");
        when(taskService.claim(event)).thenReturn(new KnowledgeDocumentTaskService.Claim(doc, task));
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(base);
        when(fingerprints.target(doc, base, null)).thenReturn(new DocumentConfigFingerprints.Snapshot(
                "parse-hash", "chunk-hash", "index-hash", "{}"));
        if ("parse".equals(stage)) {
            when(extractionService.extract(doc, true)).thenReturn(extraction);
        } else {
            when(extractionService.publishedExtraction(doc)).thenReturn(extraction);
        }
        if ("index".equals(stage)) {
            when(knowledgeChunkMapper.selectList(any())).thenReturn(List.of(
                    KnowledgeChunkDO.builder().id("parent").chunkType("parent_text").content("parent body").build(),
                    KnowledgeChunkDO.builder().id("old").chunkType("text").enabled(0).content("manual edit")
                            .parentChunkId("parent").relationChunks("[\"parent\"]").build()));
        }
        assertTrue(documents.executeChunk(event));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkDO>> prepared = ArgumentCaptor.forClass(List.class);
        verify(indexWriter).process(eq(doc), eq(base), prepared.capture(), eq(task), eq(extraction));
        if (!"parse".equals(stage)) verify(extractionService, never()).extract(any(), anyBoolean());
        if ("index".equals(stage)) {
            verify(documentChunkingService, never()).splitDocument(any(), any());
            var rows = prepared.getValue();
            assertEquals("manual edit", rows.get(1).getContent());
            assertEquals(0, rows.get(1).getEnabled());
            assertNotEquals("old", rows.get(1).getId());
            assertEquals(rows.get(0).getId(), rows.get(1).getParentChunkId());
            assertEquals("[\"" + rows.get(0).getId() + "\"]", rows.get(1).getRelationChunks());
        } else {
            assertEquals(List.of("abcde", "fghij"),
                    prepared.getValue().stream().map(KnowledgeChunkDO::getContent).toList());
        }
    }
}
