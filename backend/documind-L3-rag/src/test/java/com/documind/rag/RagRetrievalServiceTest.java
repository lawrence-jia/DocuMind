package com.documind.rag;

import com.documind.kb.service.*;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.retrieval.RagRetrievalService;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagRetrievalServiceTest {
    final KnowledgeBaseCatalog catalog = mock(KnowledgeBaseCatalog.class);
    final EmbeddingService embeddings = mock(EmbeddingService.class);
    final KnowledgeVectorSearchService search = mock(KnowledgeVectorSearchService.class);
    final RagChatProperties properties = new RagChatProperties();
    final RagRetrievalService service = new RagRetrievalService(catalog, embeddings, search, properties);
    final KnowledgeBaseCatalog.Scope scope = new KnowledgeBaseCatalog.Scope("kb", "文档库", "server-space", "kb-model");
    final float[] vector = {1, 2};

    void ready() {
        when(catalog.requireReady("kb")).thenReturn(scope);
        when(embeddings.embed("question", "kb-model")).thenReturn(List.of(1f, 2f));
    }
    @Test void usesServerScopeAndKbModelAndFiltersByDistance() {
        ready();
        when(search.search("server-space", vector, 5)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "near", 0.1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "far", 0.8, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("c", "doc", "kb", "invalid", Double.NaN, "指南.pdf", "pdf")));
        var result = service.retrieve("kb", "question");
        assertEquals(List.of("a"), result.hits().stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(embeddings).embed("question", "kb-model"); verify(search).search("server-space", vector, 5);
    }
    @Test void multipleQuestionsAreDeduplicatedAndRankedByDistance() {
        ready();
        when(embeddings.embed("second", "kb-model")).thenReturn(List.of(2f, 3f));
        when(search.search("server-space", vector, 5)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "a", .3, "指南.pdf", "pdf")));
        when(search.search("server-space", new float[]{2, 3}, 5)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "a", .1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "b", .2, "指南.pdf", "pdf")));
        var result = service.retrieveMany("kb", List.of("question", "second"));
        assertEquals(List.of("a", "b"), result.hits().stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        assertEquals(.1, result.hits().get(0).distance());
    }
    @Test void missingKbStopsBeforeModelAndDatabaseSearch() {
        when(catalog.requireReady("missing")).thenThrow(new IllegalArgumentException("not ready"));
        assertThrows(RuntimeException.class, () -> service.retrieve("missing", "question"));
        verifyNoInteractions(embeddings, search);
    }
    @Test void infrastructureErrorIsNotConvertedToNoEvidence() {
        ready(); when(search.search("server-space", vector, 5)).thenThrow(new IllegalStateException("DB unavailable"));
        assertThrows(IllegalStateException.class, () -> service.retrieve("kb", "question"));
    }
    @Test void emptyResultIsAnExplicitBusinessBranch() {
        ready(); when(search.search("server-space", vector, 5)).thenReturn(List.of());
        assertFalse(service.retrieve("kb", "question").hasEvidence());
    }
    @Test void blankOrTooLongQuestionDoesNotCallDownstream() {
        assertThrows(RuntimeException.class, () -> service.retrieve("kb", " "));
        assertThrows(RuntimeException.class, () -> service.retrieve("kb", "😀".repeat(2001)));
        verifyNoInteractions(catalog, embeddings, search);
    }
}
