package com.documind.kb.service.impl;

import com.documind.doc.chunk.blockaware.DocumentChunkingService;
import com.documind.doc.parser.DocumentExtractor;
import com.documind.doc.parser.DocumentParsingProperties;
import com.documind.doc.parser.ParserEngineRegistry;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.ingestion.IngestionPolicy;
import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentConfigFingerprintsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final DocumentParsingProperties parsing = new DocumentParsingProperties();
    private final DocumentExtractor parser = new DocumentExtractor(new ParserEngineRegistry(List.of()), parsing, json, null);
    private final KnowledgeDocumentExtractionService extractions =
            new KnowledgeDocumentExtractionService(null, null, null, null, parser, json, null, null, null);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final EmbeddingModelRegistry models = mock(EmbeddingModelRegistry.class);
    private final DocumentConfigFingerprints fingerprints = new DocumentConfigFingerprints(extractions,
            new DocumentChunkingService(json), new IngestionPolicy(new ChunkEnrichmentProperties(), json),
            json, bases, models);
    private final KnowledgeDocumentDO doc = KnowledgeDocumentDO.builder()
            .id("doc").docName("manual.txt").fileUrl("file").fileType("txt").fileHash("contents")
            .chunkStrategy("fixed_size").build();
    private final KnowledgeBaseDO base = KnowledgeBaseDO.builder()
            .id("kb").collectionName("space").embeddingModel("model").build();

    @AfterEach void shutdown() {
        parser.shutdown();
    }

    @Test void normalizedDefaultsAndJsonKeyOrderProduceIdenticalHashes() {
        doc.setChunkConfig("{\"chunkSize\":512,\"overlapSize\":128}");
        base.setEnrichmentConfig("{\"modelId\":\"rewrite\",\"maxTags\":5}");
        var original = fingerprints.target(doc, base, "extract");
        assertNull(original.staleStage(publish(original)));
        doc.setParserEngine(" AUTO ");
        doc.setParserConfig("{\"xlsx_first_row_as_header\":false,\"ocr_mode\":\"auto\",\"ocr_language\":\"chi_sim+eng\"}");
        doc.setChunkConfig("{}");
        base.setEnrichmentConfig("{\"maxTags\":5,\"modelId\":\"rewrite\"}");
        doc.setFileUrl("changed-storage-path");
        var equivalent = fingerprints.target(doc, base, "extract");
        assertEquals(original, equivalent);
        assertTrue(original.config().contains("\"extractionId\":\"extract\""));
        assertEquals(64, original.parse().length());
        assertEquals(64, original.chunk().length());
        assertEquals(64, original.index().length());
    }

    @Test void identifiesTheEarliestChangedStageIncludingOcrAndParserRevisions() {
        assertEquals("parse", fingerprints.target(doc, base, null).staleStage(doc));
        var published = fingerprints.target(doc, base, "extract");
        publish(published);

        base.setEnrichmentConfig("{\"maxTags\":6}");
        assertEquals("index", fingerprints.target(doc, base, null).staleStage(doc));
        doc.setChunkConfig("{\"overlapSize\":0}");
        var changed = fingerprints.target(doc, base, null);
        assertEquals("chunk", changed.staleStage(doc));
        assertEquals(published.parse(), changed.parse());
        assertNotEquals(published.index(), changed.index());

        doc.setParserConfig("{\"ocr_mode\":\"off\"}");
        assertEquals("parse", fingerprints.target(doc, base, null).staleStage(doc));
        doc.setParserConfig(null);
        ReflectionTestUtils.setField(extractions, "deferImageOcr", false);
        assertEquals("parse", fingerprints.target(doc, base, null).staleStage(doc));
        ReflectionTestUtils.setField(extractions, "deferImageOcr", true);
        var rules = new java.util.HashMap<>(parsing.getRules());
        rules.put("txt", "simple");
        parsing.setRules(rules);
        assertEquals("parse", fingerprints.target(doc, base, null).staleStage(doc));
        rules.remove("txt");
        parsing.setRules(rules);
        doc.setFileHash("different-bytes");
        assertEquals("parse", fingerprints.target(doc, base, null).staleStage(doc));
    }

    @Test void indexedKnowledgeBaseRejectsChangingThePublishedEmbeddingModel() {
        publish(fingerprints.target(doc, base, "extract"));
        base.setEmbeddingModel("another-model");
        when(bases.hasIndexedData("kb", "space")).thenReturn(true);
        var candidate = new AiModelProperties.ModelCandidate();
        when(models.resolve("another-model")).thenReturn(new EmbeddingModelRegistry.ResolvedModel(candidate, null));
        assertEquals("index", fingerprints.target(doc, base, null).staleStage(doc));
        assertThrows(ClientException.class, () -> fingerprints.requireSameEmbeddingModel(doc, base));
        when(models.matches("model", candidate)).thenReturn(true);
        assertDoesNotThrow(() -> fingerprints.requireSameEmbeddingModel(doc, base));
    }

    private KnowledgeDocumentDO publish(DocumentConfigFingerprints.Snapshot snapshot) {
        doc.setParseFingerprint(snapshot.parse());
        doc.setChunkFingerprint(snapshot.chunk());
        doc.setIndexFingerprint(snapshot.index());
        doc.setPublishedConfig(snapshot.config());
        return doc;
    }
}
