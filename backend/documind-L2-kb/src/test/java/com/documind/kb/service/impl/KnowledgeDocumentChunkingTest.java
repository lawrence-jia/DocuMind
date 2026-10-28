package com.documind.kb.service.impl;

import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.doc.parser.TikaDocumentParser;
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
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 算法与业务入口共用配置；任务生命周期/原子发布另由真实 PostgreSQL 测试验证。 */
@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentChunkingTest {
    @Mock KnowledgeBaseMapper knowledgeBaseMapper;
    @Mock KnowledgeDocumentMapper documentMapper;
    @Mock KnowledgeDocumentChunkLogMapper chunkLogMapper;
    @Mock KnowledgeChunkService chunkService;
    @Mock FileStorageService fileStorageService;
    @Mock TikaDocumentParser tikaDocumentParser;
    @Mock VectorStoreService vectorStoreService;
    @Mock KnowledgeDocumentIndexWriter indexWriter;
    @Mock KnowledgeDocumentTaskService taskService;
    @Mock com.documind.repository.embedding.ChunkEmbeddingService chunkEmbeddingService;
    @Mock com.documind.repository.vector.config.RagVectorProperties ragVectorProperties;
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
    private void knowledgeBaseExists() {
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder()
                .id("kb").collectionName("space").embeddingModel("test-model").build());
    }

    @Test void workerUsesConfiguredWindowsAndPreallocatedIds() throws Exception {
        knowledgeBaseExists();
        claim("{\"chunkSize\":4,\"overlapSize\":1}");
        when(ragVectorProperties.getDimension()).thenReturn(3);
        when(fileStorageService.openStream("file")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tikaDocumentParser.parse(any(), eq("test.txt"))).thenReturn("abcdefghij");
        var vectors = List.of(new com.documind.repository.vector.model.VectorChunk("a",0,"abcd", Map.of(),new float[]{1,2,3}));
        when(chunkEmbeddingService.embedChunks(anyList(), eq("test-model"), eq(3))).thenReturn(vectors);
        assertTrue(documents.executeChunk(event));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkDO>> prepared = ArgumentCaptor.forClass(List.class);
        verify(indexWriter).replace(any(), any(), prepared.capture(), same(vectors), any());
        assertEquals(List.of("abcd", "defg", "ghij"), prepared.getValue().stream().map(KnowledgeChunkDO::getContent).toList());
        assertTrue(prepared.getValue().stream().allMatch(c -> c.getId() != null));
    }
    @Test void malformedConfigurationFailsBeforePublication() {
        knowledgeBaseExists(); claim("{");
        assertFalse(documents.executeChunk(event));
        verify(taskService).fail(eq(event), contains("JSON"), any());
        verifyNoInteractions(indexWriter, fileStorageService);
    }
    @Test void emptyDocumentFailsBeforePublication() throws Exception {
        knowledgeBaseExists(); claim("{}");
        when(fileStorageService.openStream("file")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tikaDocumentParser.parse(any(), any())).thenReturn(" \n ");
        assertFalse(documents.executeChunk(event));
        verifyNoInteractions(indexWriter);
        verify(taskService).fail(eq(event), contains("正文"), any());
    }
    @Test void missingKnowledgeBaseFailsInsteadOfSkippingIndexing() {
        claim("{}");
        assertFalse(documents.executeChunk(event));
        verify(taskService).fail(eq(event), contains("知识库不存在"), any());
        verifyNoInteractions(indexWriter, chunkEmbeddingService, fileStorageService);
    }
    @Test void missingCollectionFailsInsteadOfReportingSuccess() {
        claim("{}");
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").build());
        assertFalse(documents.executeChunk(event));
        verify(taskService).fail(eq(event), contains("向量空间"), any());
        verifyNoInteractions(indexWriter, chunkEmbeddingService, fileStorageService);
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
    @Test void unsupportedPipelineCannotSilentlyRunAsDirectChunking() {
        var doc = document("{}"); doc.setProcessMode("pipeline");
        when(documentMapper.selectById("doc")).thenReturn(doc);
        assertThrows(ClientException.class, () -> documents.startChunk("doc"));
    }
    @Test void uploadRejectsBadConfigurationBeforeUploadingFile() {
        when(knowledgeBaseMapper.selectById("kb")).thenReturn(KnowledgeBaseDO.builder().id("kb").build());
        var request = new KnowledgeDocumentUploadDTO(); request.setSourceType("file"); request.setChunkStrategy("unknown");
        assertThrows(ClientException.class, () -> documents.upload("kb", request, null));
        verifyNoInteractions(fileStorageService);
        verify(documentMapper, never()).insert(any(KnowledgeDocumentDO.class));
    }
    @Test void refreshUsesCandidateFileAndNormalizesTypeBeforeAtomicPublication() throws Exception {
        knowledgeBaseExists(); claim("{}"); when(ragVectorProperties.getDimension()).thenReturn(3);
        when(fileStorageService.openStream("space/refresh-task")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tikaDocumentParser.parse(any(),eq("new.txt"))).thenReturn("refreshed text");
        when(chunkEmbeddingService.embedChunks(anyList(),eq("test-model"),eq(3))).thenReturn(List.of());
        var stored=com.documind.repository.storage.dto.StoredFileDTO.builder().url("space/refresh-task")
                .originalFilename("new.txt").detectedType("text/plain").size(14L).build();
        assertTrue(documents.executeRefresh(event,stored));
        var snapshot=ArgumentCaptor.forClass(KnowledgeDocumentDO.class);
        verify(indexWriter).replace(snapshot.capture(),any(),anyList(),anyList(),any());
        assertEquals("space/refresh-task",snapshot.getValue().getFileUrl());
        assertEquals("new.txt",snapshot.getValue().getDocName()); assertEquals("txt",snapshot.getValue().getFileType());
        verify(documentMapper,never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }
    @Test void refreshParseFailureDoesNotPublishCandidateMetadataOrIndex() throws Exception {
        knowledgeBaseExists(); claim("{}");
        when(fileStorageService.openStream("space/refresh-task")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(tikaDocumentParser.parse(any(),eq("new.txt"))).thenThrow(new IllegalStateException("parse failed"));
        var stored=com.documind.repository.storage.dto.StoredFileDTO.builder().url("space/refresh-task")
                .originalFilename("new.txt").detectedType("text/plain").size(14L).build();
        assertFalse(documents.executeRefresh(event,stored));
        verify(taskService).fail(eq(event),contains("parse failed"),any()); verifyNoInteractions(indexWriter,chunkEmbeddingService);
        verify(documentMapper,never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

}
