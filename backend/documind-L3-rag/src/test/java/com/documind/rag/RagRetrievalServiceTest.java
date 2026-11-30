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
    final RagRetrievalService service = new RagRetrievalService(catalog, embeddings, search, properties, reranker);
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

    @Test void weightedRrfPrioritizesVectorOverKeywordAtEqualRank() {
        ready();
        var denseOnly = new KnowledgeVectorSearchService.Hit("v1", "doc1", "kb", "dense hit", .1, "A", "txt");
        var kwOnly = new KnowledgeVectorSearchService.Hit("k1", "doc2", "kb", "keyword hit", null, "B", "txt",
                List.of(), "keyword", .9, List.of("k1"), List.of("k1"));
        when(search.search("server-space", vector, 5)).thenReturn(List.of(denseOnly));
        when(search.searchKeywords("server-space", "question", 5)).thenReturn(List.of(kwOnly));

        var result = retrieve("kb", "question");
        assertEquals(List.of("v1", "k1"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void lowRecallTriggersWeKnoraLocalKeywordQueryExpansion() {
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList())).thenAnswer(call -> call.getArgument(1));
        when(search.searchKeywords("server-space", "什么是特殊教育需要", 5)).thenReturn(List.of());
        var recovered = new KnowledgeVectorSearchService.Hit("p70", "doc", "kb", "特殊教育需求说明", null, "Title", "txt",
                List.of(), "keyword", .8, List.of("p70"), List.of("p70"));
        when(search.searchKeywords("server-space", "特殊教育需要", 10)).thenReturn(List.of(recovered));

        var result = retrieve("kb", "什么是特殊教育需要");
        assertEquals(List.of("p70"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(search).searchKeywords("server-space", "特殊教育需要", 10);
    }

    @Test void sufficientInitialRecallSkipsWeKnoraQueryExpansion() {
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList())).thenAnswer(call -> call.getArgument(1));
        var fiveHits = java.util.stream.IntStream.range(0, 5)
                .mapToObj(i -> new KnowledgeVectorSearchService.Hit("c" + i, "doc", "kb", "content " + i, null, "Title", "txt",
                        List.of(), "keyword", .9 - i * 0.1, List.of("c" + i), List.of("c" + i)))
                .toList();
        when(search.searchKeywords("server-space", "什么是特殊教育需要", 5)).thenReturn(fiveHits);

        var result = retrieve("kb", "什么是特殊教育需要");
        assertEquals(5, result.size());
        verify(search, never()).searchKeywords(eq("server-space"), eq("特殊教育需要"), anyInt());
    }

    private List<RagEvidence> retrieve(String kbId, String... questions) {
        return service.retrieveRouted(List.of(new RagRetrievalService.Target(kbId, List.of(questions), 0)), () -> false);
    }

    private List<KnowledgeVectorSearchService.Hit> hits(List<RagEvidence> result) {
        return result.stream().map(item -> ((RagEvidence.Vector) item).hit()).toList();
    }

}
