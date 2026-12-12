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

    private KnowledgeDocumentDO document(String config) {
        return KnowledgeDocumentDO.builder().id("doc").kbId("kb").enabled(1)
                .docName("test.txt").fileUrl("file").chunkStrategy("auto").chunkConfig(config).build();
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

    @Test void workerUsesConfiguredAdaptiveSizeAndPreallocatedIds() throws Exception {
        knowledgeBaseExists();
        claim("{\"chunkSize\":5,\"overlapSize\":0}");

        when(extractionService.extract(any(), eq(false))).thenReturn(extraction("abcd。efgh。ijkl"));

        assertTrue(documents.executeChunk(event));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkDO>> prepared = ArgumentCaptor.forClass(List.class);
        verify(indexWriter).process(any(), any(), prepared.capture(), any(),any());
        assertEquals(List.of("abcd。", "efgh。", "ijkl"), prepared.getValue().stream().map(KnowledgeChunkDO::getContent).toList());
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
        when(documentMapper.selectByIdForUpdate("doc")).thenReturn(document("{}"));
        var request = new KnowledgeDocumentUpdateRequest(); request.setChunkConfig("{\"overlapSize\":0}");
        documents.update("doc", request);
        ArgumentCaptor<KnowledgeDocumentDO> saved = ArgumentCaptor.forClass(KnowledgeDocumentDO.class);
        verify(documentScheduleService).sync(any(), saved.capture());
        var actual = documentChunkingService.resolve(saved.getValue().getChunkStrategy(), saved.getValue().getChunkConfig());
        assertEquals(0, actual.options().toConfigMap().get("overlapSize"));
        assertEquals(512, actual.options().toConfigMap().get("chunkSize"));
    }
    @Test void invalidUpdateDoesNotWriteConfiguration() {
        when(documentMapper.selectByIdForUpdate("doc")).thenReturn(document("{}"));
        var request = new KnowledgeDocumentUpdateRequest(); request.setChunkConfig("{\"chunkSize\":10,\"overlapSize\":-1}");
        assertThrows(ClientException.class, () -> documents.update("doc", request));
        verify(documentMapper, never()).updateDocumentSettings(any(), any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pending", "failed", "completed"})
    void manualSubmissionUsesTheCurrentDocumentAndAcceptsThroughTheQueue(String status) {
        var doc = document("{}");
        doc.setStatus(status);
        when(documentMapper.selectById("doc")).thenReturn(doc);
        when(taskService.prepare(same(doc), eq("tester"))).thenReturn(event);
        org.springframework.test.util.ReflectionTestUtils.setField(documents, "chunkTopic", "chunk-test");
        doAnswer(call -> {
            java.util.function.Consumer<Object> accept = call.getArgument(4);
            accept.accept(null);
            return null;
        }).when(messageQueueProducer).sendInTransaction(eq("chunk-test"), eq("task"), anyString(), same(event), any());

        com.documind.foundation.context.UserContext.set(com.documind.foundation.context.LoginUser.builder()
                .userId("u").username("tester").build());
        try {
            documents.startChunk("doc");
        } finally {
            com.documind.foundation.context.UserContext.clear();
        }
        var order = inOrder(taskService, messageQueueProducer);
        order.verify(taskService).prepare(doc, "tester");
        order.verify(messageQueueProducer).sendInTransaction(eq("chunk-test"), eq("task"), anyString(), same(event), any());
        order.verify(taskService).accept(event);
        verify(documentMapper, never()).insert(any(KnowledgeDocumentDO.class));
    }
    @Test void uploadRejectsBadConfigurationBeforeUploadingFile() {
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").initStatus("ready").build());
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
        verify(documentMapper, never()).updateDocumentSettings(any(), any());
    }
    @Test void refreshParseFailureDoesNotPublishCandidateMetadataOrIndex() throws Exception {
        knowledgeBaseExists(); claim("{}");
        when(extractionService.extract(any(),eq(false))).thenThrow(new IllegalStateException("parse failed"));
        var stored=com.documind.repository.storage.dto.StoredFileDTO.builder().url("space/refresh-task")
                .originalFilename("new.txt").detectedType("text/plain").size(14L).build();
        assertFalse(documents.executeRefresh(event,stored));
        verify(taskService).fail(eq(event),contains("parse failed"),any()); verifyNoInteractions(indexWriter);
        verify(documentMapper, never()).updateDocumentSettings(any(), any());
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void uploadReportsExactDuplicateAndAcceptsExplicitReplacement(boolean replace) throws Exception {
        var kb=KnowledgeBaseDO.builder().id("kb").collectionName("space").embeddingModel("model").initStatus("ready").build();
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(kb);when(knowledgeBaseMapper.lockById("kb")).thenReturn(kb);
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
        when(documentMapper.findFirstActiveIdByHash(eq("kb"), anyString())).thenReturn("existing");
        if (replace) when(documentMapper.selectByIdForUpdate("existing")).thenReturn(predecessor);
        com.documind.foundation.context.UserContext.set(com.documind.foundation.context.LoginUser.builder().userId("u").username("tester").build());
        try {
            var request=new KnowledgeDocumentUploadDTO();request.setSourceType("file");
            if (replace) request.setSupersedesDocId("existing");
            var result=documents.upload("kb",request,new org.springframework.mock.web.MockMultipartFile("file","a.txt","text/plain","data".getBytes()));
            assertEquals("running",result.getStatus());
            assertEquals("existing", result.getDuplicateOfDocId());
            assertEquals(replace ? "original-family" : result.getId(), result.getDocFamilyId());
            assertEquals(replace ? "existing" : null, result.getSupersedesDocId());
            verify(documentMapper, never()).updateById(any());
            var order=inOrder(fileStorageService,messageQueueProducer,documentMapper,taskService);
            order.verify(fileStorageService).uploadAtKey(eq("staged"),any(),eq(4L),eq("a.txt"),anyString());
            order.verify(messageQueueProducer).sendInTransaction(eq("upload-test"),eq("automatic-task"),anyString(),any(),any());
            order.verify(documentMapper).insert(argThat((KnowledgeDocumentDO doc) -> cn.hutool.crypto.SecureUtil.sha256("data").equals(doc.getFileHash())));order.verify(taskService).accept(any(KnowledgeDocumentChunkEvent.class));
            verifyNoInteractions(extractionService,indexWriter);
        } finally {com.documind.foundation.context.UserContext.clear();}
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
        var extraction = extraction("abcd。efghi");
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
            when(knowledgeChunkMapper.listPublishedTextAndParentChunks("doc", 1L)).thenReturn(List.of(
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
            assertEquals(List.of("abcd。", "efghi"),
                    prepared.getValue().stream().map(KnowledgeChunkDO::getContent).toList());
        }
    }
}
