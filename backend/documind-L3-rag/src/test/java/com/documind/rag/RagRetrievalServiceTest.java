package com.documind.rag;

import com.documind.kb.service.*;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.repository.rerank.ConfiguredReranker;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagRetrievalServiceTest {
    @Test void keywordOnlyKnowledgeBasesNeverRequestAnEmbeddingModel() {
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList())).thenAnswer(call -> call.getArgument(1));
        when(search.searchKeywords("server-space", "question", 5)).thenReturn(List.of(new KnowledgeVectorSearchService.Hit("text", "doc", "kb", "keyword evidence", null, "Title", "txt", List.of(), "keyword", .5, List.of("text"), List.of("text"))));
        assertFalse(retrieve("kb", "question").isEmpty());
        verifyNoInteractions(embeddings);
        verify(search, never()).search(anyString(), any(), anyInt());
    }

    final KnowledgeBaseCatalog catalog = mock(KnowledgeBaseCatalog.class);
    final EmbeddingService embeddings = mock(EmbeddingService.class);
    final KnowledgeVectorSearchService search = mock(KnowledgeVectorSearchService.class);
    final RagChatProperties properties = new RagChatProperties();
    final ConfiguredReranker reranker = mock(ConfiguredReranker.class);
    final RagRetrievalService service = new RagRetrievalService(catalog, embeddings, search, properties, Optional.empty(), reranker);
    final KnowledgeBaseCatalog.Scope scope = new KnowledgeBaseCatalog.Scope("kb", "文档库", "server-space", "kb-model");
    final float[] vector = {1, 2};

    void ready() {
        when(search.expand(anyString(),anyList())).thenAnswer(call->call.getArgument(1));
        when(catalog.requireReady("kb")).thenReturn(scope);
        when(embeddings.embed("question", "kb-model")).thenReturn(List.of(1f, 2f));
    }
    @Test void usesServerScopeAndKbModelAndFiltersByDistance() {
        ready();
        when(search.search("server-space", vector, 5)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "near", 0.1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "far", 0.8, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("c", "doc", "kb", "invalid", Double.NaN, "指南.pdf", "pdf")));
        var result = retrieve("kb", "question");
        assertEquals(List.of("a"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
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
        var result = retrieve("kb", "question", "second");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        assertEquals(.1, hits(result).get(0).distance());
    }
    @Test void keywordAndDenseVotesFuseBeforeRerankAndContextExpansion() {
        ready();var a=new KnowledgeVectorSearchService.Hit("a","doc","kb","alpha",.1,"Title","txt");var b=new KnowledgeVectorSearchService.Hit("b","doc","kb","beta",.2,"Title","txt");
        when(search.search("server-space",vector,5)).thenReturn(List.of(a,b));
        when(search.searchKeywords("server-space","question",5)).thenReturn(List.of(new KnowledgeVectorSearchService.Hit("b","doc","kb","beta",null,"Title","txt",List.of(),"keyword",.5,List.of("b"),List.of("b"))));

        when(reranker.rank(eq("question"),anyList())).thenReturn(List.of(new com.documind.repository.rerank.ConfiguredReranker.Rank(1,.99),new com.documind.repository.rerank.ConfiguredReranker.Rank(0,.1)));
        var result=retrieve("kb","question");assertEquals(List.of("a","b"),hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        var order=inOrder(reranker,search);order.verify(search).search("server-space",vector,5);order.verify(search).searchKeywords("server-space","question",5);order.verify(reranker).rank(eq("question"),eq(List.of("beta","alpha")));order.verify(search).expand(eq("server-space"),anyList());
    }
    @Test void missingKbStopsBeforeModelAndDatabaseSearch() {
        when(catalog.requireReady("missing")).thenThrow(new IllegalArgumentException("not ready"));
        assertThrows(RuntimeException.class, () -> retrieve("missing", "question"));
        verifyNoInteractions(embeddings, search);
    }
    @Test void infrastructureErrorIsNotConvertedToNoEvidence() {
        ready(); when(search.search("server-space", vector, 5)).thenThrow(new IllegalStateException("DB unavailable"));
        assertThrows(IllegalStateException.class, () -> retrieve("kb", "question"));
    }
    @Test void emptyResultIsAnExplicitBusinessBranch() {
        ready(); when(search.search("server-space", vector, 5)).thenReturn(List.of());
        assertTrue(retrieve("kb", "question").isEmpty());
    }
    @Test void blankOrTooLongQuestionDoesNotCallDownstream() {
        assertThrows(RuntimeException.class, () -> retrieve("kb", " "));
        assertThrows(RuntimeException.class, () -> retrieve("kb", "😀".repeat(2001)));
        verifyNoInteractions(catalog, embeddings, search);
    }
    @Test void routedCandidatesShareEmbeddingAndRerankBeforeScopedExpansion() {
        ready();
        var second = new KnowledgeBaseCatalog.Scope("second", "Other library", "other-space", "kb-model");
        when(catalog.requireReady("second")).thenReturn(second);
        var first = new KnowledgeVectorSearchService.Hit("a", "doc-a", "kb", "alpha", .1, "A", "txt");
        var other = new KnowledgeVectorSearchService.Hit("b", "doc-b", "second", "beta", .2, "B", "pdf");
        when(search.search("server-space", vector, 5)).thenReturn(List.of(first));
        when(search.search("other-space", vector, 5)).thenReturn(List.of(other));
        when(reranker.rank("question", List.of("alpha", "beta"))).thenReturn(
                List.of(new ConfiguredReranker.Rank(1, .8)));
        var targets = List.of(new RagRetrievalService.Target("kb", List.of("question"), 5),
                new RagRetrievalService.Target("second", List.of("question"), 5));
        var result = service.retrieveRouted(targets, () -> false);
        assertEquals(List.of("second", "kb"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::kbId).toList());
        verify(embeddings, times(1)).embed("question", "kb-model");
        var order = inOrder(reranker, search);
        order.verify(reranker).rank("question", List.of("alpha", "beta"));
        order.verify(search).expand("other-space", List.of(other));
        order.verify(search).expand("server-space", List.of(first));
    }

    @Test void multihopGateSkipsExpansionWhenSingleQuestionTopScoreMeetsThreshold() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search("server-space", vector, 5)).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.90),
                new ConfiguredReranker.Rank(1, 0.20)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(search, never()).expandByTerms(anyString(), anyString(), anyList(), anySet(), anyInt(), anyInt());
        verify(reranker, times(1)).rank(eq("question"), anyList());
    }

    @Test void multihopGateRunsExpansionWhenTopScoreBelowThreshold() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        var hop2 = new KnowledgeVectorSearchService.Hit("c", "doc2", "kb", "gamma bridge", null, "Bridge", "txt",
                List.of(), "keyword", .8, List.of("c"), List.of("c"));
        when(search.search("server-space", vector, 5)).thenReturn(List.of(a, b));
        when(search.expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt()))
                .thenReturn(List.of(hop2));
        when(reranker.rank(eq("question"), eq(List.of("alpha", "beta")))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.70),
                new ConfiguredReranker.Rank(1, 0.40)));
        when(reranker.rank(eq("question"), eq(List.of("alpha", "beta", "gamma bridge")))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.85),
                new ConfiguredReranker.Rank(2, 0.80),
                new ConfiguredReranker.Rank(1, 0.30)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "c", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt());
        verify(reranker, times(2)).rank(eq("question"), anyList());
    }

    @Test void multihopGateDoesNotSkipWhenMultipleSubQuestionsPresent() {
        ready();
        when(embeddings.embed("second", "kb-model")).thenReturn(List.of(2f, 3f));
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search("server-space", vector, 5)).thenReturn(List.of(a));
        when(search.search("server-space", new float[]{2, 3}, 5)).thenReturn(List.of(b));
        when(reranker.rank(eq("question\nsecond"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.95),
                new ConfiguredReranker.Rank(1, 0.50)));

        retrieve("kb", "question", "second");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question second"), anyList(), anySet(), anyInt(), anyInt());
    }

    @Test void multihopGateDoesNotSkipOnSyntheticFallbackScoreOrWhenGateDisabled() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search("server-space", vector, 5)).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of());

        retrieve("kb", "question");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt());

        reset(search, reranker);
        ready();
        properties.setMultihopSkipThreshold(0.0);
        when(search.search("server-space", vector, 5)).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.99),
                new ConfiguredReranker.Rank(1, 0.10)));

        retrieve("kb", "question");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt());
    }

    private List<RagEvidence> retrieve(String kbId, String... questions) {
        return service.retrieveRouted(List.of(new RagRetrievalService.Target(kbId, List.of(questions), 0)), () -> false);
    }

    private List<KnowledgeVectorSearchService.Hit> hits(List<RagEvidence> result) {
        return result.stream().map(item -> ((RagEvidence.Vector) item).hit()).toList();
    }

}
