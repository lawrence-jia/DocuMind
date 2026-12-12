package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.doc.parser.DocumentExtraction;
import com.documind.doc.parser.DocumentExtractor;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentExtractionDO;
import com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.repository.storage.FileStorageService;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;

class KnowledgeDocumentExtractionServiceTest {
    static com.documind.repository.resource.ResourceCatalog catalog() {
        var catalog = mock(com.documind.repository.resource.ResourceCatalog.class);
        var row = new com.documind.repository.resource.StoredResource();
        row.setHandle("AAAAAAAAAAAAAAAAAAAAAA");
        when(catalog.storeBytes(
                        anyString(), any(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(row);
        return catalog;
    }

    @Test
    void imageBindingPreservesUnicodePageRangesAndNeverPersistsInlineImageBytesInJson()
            throws Exception {
        String first =
                "中文😀\n\n"
                        + "![扫描](images/p2.png \"扫描原图\")\n\n"
                        + "<img src=\"images/p2.png\" alt=\"截图\">\n\n"
                        + "识别文字12345";
        String tail = "\n\nthird page";
        int boundary = first.codePointCount(0, first.length());
        var original =
                new DocumentExtraction(
                        first + tail,
                        "builtin",
                        Map.of(),
                        List.of(
                                new DocumentExtraction.SourceBlock(0, boundary, Map.of("page", 2)),
                                new DocumentExtraction.SourceBlock(
                                        boundary + 2, boundary + tail.length(), Map.of("page", 3))),
                        List.of(
                                new DocumentExtraction.Asset(
                                        "abc",
                                        "images/p2.png",
                                        "image/png",
                                        "12345",
                                        "scanned_pdf",
                                        new byte[] {1, 2, 3})));
        var result =
                new ResourceExtractionProcessor(
                                new DocumentAssetResolver(
                                        mock(
                                                com.documind.foundation.http.PublicFileHttpClient
                                                        .class),
                                        new com.documind.repository.resource.ResourceProperties()),
                                catalog())
                        .prepare(original, "kb:kb", false);
        var codepoints = result.markdown().codePoints().toArray();
        var third = result.sourceBlocks().get(1);
        assertEquals(
                "third page", new String(codepoints, third.start(), third.end() - third.start()));
        assertTrue(result.markdown().contains("resource://AAAAAAAAAAAAAAAAAAAAAA"));
        assertFalse(result.markdown().contains("images/p2.png"));
        var mapper = new ObjectMapper();
        String stored = mapper.writeValueAsString(result);
        assertFalse(stored.contains("AQID"));
        assertEquals(
                result.markdown(), mapper.readValue(stored, DocumentExtraction.class).markdown());
    }

    @Test
    void cacheHitNeverReopensOrReparsesOriginal() throws Exception {
        var documents = mock(KnowledgeDocumentMapper.class);
        var bases = mock(com.documind.kb.dao.mapper.KnowledgeBaseMapper.class);
        when(bases.selectById("kb"))
                .thenReturn(com.documind.kb.dao.entity.KnowledgeBaseDO.builder().id("kb").build());
        var cache = mock(KnowledgeDocumentExtractionMapper.class);
        var storage = mock(FileStorageService.class);
        var extractor = mock(DocumentExtractor.class);
        when(extractor.normalizeEngine(any())).thenReturn("auto");
        when(extractor.normalizeConfig(any())).thenReturn("{}");
        when(extractor.cacheIdentity()).thenReturn("service-v1");
        var json = new ObjectMapper();
        var row = new KnowledgeDocumentExtractionDO();
        row.setResultJson(
                json.writeValueAsString(
                        new DocumentExtraction(
                                "cached OCR 12345", "builtin", Map.of(), List.of(), List.of())));
        when(cache.selectById(anyString())).thenReturn(row);
        var service =
                new KnowledgeDocumentExtractionService(
                        documents,
                        bases,
                        cache,
                        storage,
                        extractor,
                        json,
                        mock(ResourceExtractionProcessor.class),
                        mock(com.documind.repository.resource.ResourceCatalog.class),
                        mock(PlatformTransactionManager.class));
        var doc =
                KnowledgeDocumentDO.builder()
                        .id("doc")
                        .kbId("kb")
                        .fileUrl("source-v1")
                        .fileType("pdf")
                        .build();
        assertEquals("cached OCR 12345", service.extract(doc, false).document().markdown());
        verifyNoInteractions(storage, documents);
        verify(extractor, never()).extract(any(), any(), any(), any());
    }

    @Test
    void forcedReparseUsesACandidateWithoutReplacingThePublishedExtraction() throws Exception {
        var documents = mock(KnowledgeDocumentMapper.class);
        var bases = mock(com.documind.kb.dao.mapper.KnowledgeBaseMapper.class);
        var base = com.documind.kb.dao.entity.KnowledgeBaseDO.builder().id("kb").build();
        var cache = mock(KnowledgeDocumentExtractionMapper.class);
        var storage = mock(FileStorageService.class);
        var extractor = mock(DocumentExtractor.class);
        var processor = mock(ResourceExtractionProcessor.class);
        var transactions = mock(PlatformTransactionManager.class);
        var json = new ObjectMapper();
        var service = new KnowledgeDocumentExtractionService(documents, bases, cache, storage, extractor,
                json, processor, mock(com.documind.repository.resource.ResourceCatalog.class), transactions);
        var doc = KnowledgeDocumentDO.builder()
                .id("doc").kbId("kb").fileUrl("source").docName("doc.txt").fileType("txt")
                .publishedConfig("{\"extractionId\":\"previous\"}").build();
        when(extractor.normalizeEngine(any())).thenReturn("auto");
        when(extractor.normalizeConfig(any())).thenReturn("{}");
        when(extractor.cacheIdentity()).thenReturn("service-v1");
        doc.setParseFingerprint(service.inputs(doc).fingerprint());
        var previous = new KnowledgeDocumentExtractionDO();
        previous.setDocId("doc");
        previous.setResultJson(json.writeValueAsString(new DocumentExtraction(
                "published", "builtin", Map.of(), List.of(), List.of())));
        when(cache.selectById("previous")).thenReturn(previous);
        var candidate = new DocumentExtraction("candidate", "builtin", Map.of(), List.of(), List.of());
        when(bases.selectById("kb")).thenReturn(base);
        when(bases.lockById("kb")).thenReturn(base);
        when(documents.selectByIdForUpdate("doc")).thenReturn(doc);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(storage.openStream("source")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(extractor.extract(any(), eq("doc.txt"), eq("auto"), eq("{}"))).thenReturn(candidate);
        when(processor.prepare(candidate, "kb:kb", false)).thenReturn(candidate);

        var forced = service.extract(doc, true);

        assertNotEquals("previous", forced.id());
        assertEquals("candidate", forced.document().markdown());
        assertEquals("published", service.extract(doc, false).document().markdown());
        verify(cache).saveResult(argThat(row -> forced.id().equals(row.getId())));
    }
}
