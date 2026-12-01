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
        when(search.searchKeywords("server-space", "question", 30)).thenReturn(List.of(new KnowledgeVectorSearchService.Hit("text", "doc", "kb", "keyword evidence", null, "Title", "txt", List.of(), "keyword", .5, List.of("text"), List.of("text"))));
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
        when(search.search("server-space", vector, 30)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "near", 0.1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "far", 0.85, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("c", "doc", "kb", "invalid", Double.NaN, "指南.pdf", "pdf")));
        var result = retrieve("kb", "question");
        assertEquals(List.of("a"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(embeddings).embed("question", "kb-model"); verify(search).search("server-space", vector, 30);
    }
    @Test void multipleQuestionsAreDeduplicatedAndRankedByDistance() {
        ready();
        when(embeddings.embed("second", "kb-model")).thenReturn(List.of(2f, 3f));
        when(search.search("server-space", vector, 30)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "a", .3, "指南.pdf", "pdf")));
        when(search.search("server-space", new float[]{2, 3}, 30)).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "a", .1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "b", .2, "指南.pdf", "pdf")));
        var result = retrieve("kb", "question", "second");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        assertEquals(.1, hits(result).get(0).distance());
    }
    @Test void keywordAndDenseVotesFuseBeforeRerankAndContextExpansion() {
        ready();var a=new KnowledgeVectorSearchService.Hit("a","doc","kb","alpha",.1,"Title","txt");var b=new KnowledgeVectorSearchService.Hit("b","doc","kb","beta",.2,"Title","txt");
        when(search.search("server-space",vector,30)).thenReturn(List.of(a,b));
        when(search.searchKeywords("server-space","question",30)).thenReturn(List.of(new KnowledgeVectorSearchService.Hit("b","doc","kb","beta",null,"Title","txt",List.of(),"keyword",.5,List.of("b"),List.of("b"))));

        when(reranker.rank(eq("question"),anyList())).thenReturn(List.of(new com.documind.repository.rerank.ConfiguredReranker.Rank(1,.99),new com.documind.repository.rerank.ConfiguredReranker.Rank(0,.30)));
        var result=retrieve("kb","question");assertEquals(List.of("a","b"),hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        var order=inOrder(reranker,search);order.verify(search).search("server-space",vector,30);order.verify(search).searchKeywords("server-space","question",30);order.verify(reranker).rank(eq("question"),eq(List.of("Title\nbeta","Title\nalpha")));order.verify(search).expand(eq("server-space"),anyList());
    }
    @Test void missingKbStopsBeforeModelAndDatabaseSearch() {
        when(catalog.requireReady("missing")).thenThrow(new IllegalArgumentException("not ready"));
        assertThrows(RuntimeException.class, () -> retrieve("missing", "question"));
        verifyNoInteractions(embeddings, search);
    }
    @Test void infrastructureErrorIsNotConvertedToNoEvidence() {
        ready(); when(search.search("server-space", vector, 30)).thenThrow(new IllegalStateException("DB unavailable"));
        assertThrows(IllegalStateException.class, () -> retrieve("kb", "question"));
    }
    @Test void emptyResultIsAnExplicitBusinessBranch() {
        ready(); when(search.search("server-space", vector, 30)).thenReturn(List.of());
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
        when(search.search("server-space", vector, 30)).thenReturn(List.of(first));
        when(search.search("other-space", vector, 30)).thenReturn(List.of(other));
        when(reranker.rank("question", List.of("A\nalpha", "B\nbeta"))).thenReturn(
                List.of(new ConfiguredReranker.Rank(1, .8), new ConfiguredReranker.Rank(0, .4)));
        var targets = List.of(new RagRetrievalService.Target("kb", List.of("question"), 5),
                new RagRetrievalService.Target("second", List.of("question"), 5));
        var result = service.retrieveRouted(targets, () -> false);
        assertEquals(List.of("second", "kb"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::kbId).toList());
        verify(embeddings, times(1)).embed("question", "kb-model");
        var order = inOrder(reranker, search);
        order.verify(reranker).rank("question", List.of("A\nalpha", "B\nbeta"));
        order.verify(search).expand("other-space", List.of(other));
        order.verify(search).expand("server-space", List.of(first));
    }

    @Test void multihopGateSkipsExpansionWhenSingleQuestionTopScoreMeetsThreshold() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, b));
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
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, b));
        when(search.expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt()))
                .thenReturn(List.of(hop2));
        when(reranker.rank(eq("question"), eq(List.of("Title\nalpha", "Title\nbeta")))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.70),
                new ConfiguredReranker.Rank(1, 0.40)));
        when(reranker.rank(eq("question"), eq(List.of("Title\nalpha", "Title\nbeta", "Bridge\ngamma bridge")))).thenReturn(List.of(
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
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a));
        when(search.search("server-space", new float[]{2, 3}, 30)).thenReturn(List.of(b));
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
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of());

        retrieve("kb", "question");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt());

        reset(search, reranker);
        ready();
        properties.setMultihopSkipThreshold(0.0);
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.99),
                new ConfiguredReranker.Rank(1, 0.10)));

        retrieve("kb", "question");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt());
    }

    @Test void weightedRrfPrioritizesVectorOverKeywordAtEqualRank() {
        ready();
        var denseOnly = new KnowledgeVectorSearchService.Hit("v1", "doc1", "kb", "dense hit", .1, "A", "txt");
        var kwOnly = new KnowledgeVectorSearchService.Hit("k1", "doc2", "kb", "keyword hit", null, "B", "txt",
                List.of(), "keyword", .9, List.of("k1"), List.of("k1"));
        when(search.search("server-space", vector, 30)).thenReturn(List.of(denseOnly));
        when(search.searchKeywords("server-space", "question", 30)).thenReturn(List.of(kwOnly));

        var result = retrieve("kb", "question");
        assertEquals(List.of("v1", "k1"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void lowRecallTriggersWeKnoraLocalKeywordQueryExpansion() {
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList())).thenAnswer(call -> call.getArgument(1));
        when(search.searchKeywords("server-space", "什么是特殊教育需要", 30)).thenReturn(List.of());
        var recovered = new KnowledgeVectorSearchService.Hit("p70", "doc", "kb", "特殊教育需求说明", null, "Title", "txt",
                List.of(), "keyword", .8, List.of("p70"), List.of("p70"));
        when(search.searchKeywords("server-space", "特殊教育需要", 60)).thenReturn(List.of(recovered));

        var result = retrieve("kb", "什么是特殊教育需要");
        assertEquals(List.of("p70"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(search).searchKeywords("server-space", "特殊教育需要", 60);
    }

    @Test void sufficientInitialRecallSkipsWeKnoraQueryExpansion() {
        properties.setEmbeddingTopK(5);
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

    @Test void rerankThresholdDegradesAndRejectsAllLowScores() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha passage", .1, "A", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta passage", .2, "B", "txt");
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, b));

        // 1. All below fallbackMinScore (0.15) -> returns empty
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.10),
                new ConfiguredReranker.Rank(1, 0.05)));
        assertTrue(retrieve("kb", "question").isEmpty());

        // 2. Below threshold (0.20) but >= fallbackMinScore (0.15) -> keeps Top-1 fallback
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.17),
                new ConfiguredReranker.Rank(1, 0.16)));
        assertEquals(List.of("a"), hits(retrieve("kb", "question")).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());

        // 3. Threshold above degradeFloor (0.50 -> degrades to 0.35) -> keeps candidate >= 0.35
        properties.setRerankThreshold(0.50);
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.38),
                new ConfiguredReranker.Rank(1, 0.25)));
        assertEquals(List.of("a"), hits(retrieve("kb", "question")).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void mmrDemotesNearDuplicatePassageInFavorOfComplementaryHit() {
        ready();
        properties.setTopK(2);
        var a = new KnowledgeVectorSearchService.Hit("a", "doc1", "kb", "shanghai travel hotel reimbursement policy details", .1, "A", "txt");
        var dup = new KnowledgeVectorSearchService.Hit("dup", "doc2", "kb", "shanghai travel hotel reimbursement policy details", .15, "B", "txt");
        var comp = new KnowledgeVectorSearchService.Hit("comp", "doc3", "kb", "flight ticket economy class approval workflow", .2, "C", "txt");
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, dup, comp));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.90),
                new ConfiguredReranker.Rank(1, 0.85),
                new ConfiguredReranker.Rank(2, 0.80)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "comp"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void rerankPrependsTitleAndTruncatesLongPassages() {
        ready();
        properties.setRerankMaxPassageChars(16);
        var a = new KnowledgeVectorSearchService.Hit("a", "doc1", "kb", "12345678901234567890", .1, "DocA", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc2", "kb", "short", .2, "DocB", "txt");
        when(search.search("server-space", vector, 30)).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), eq(List.of("DocA\n12345678901", "DocB\nshort")))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.90),
                new ConfiguredReranker.Rank(1, 0.80)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(reranker).rank(eq("question"), eq(List.of("DocA\n12345678901", "DocB\nshort")));
    }

    @Test void parentSlotCollapseBeforeTopKPreventsSiblingsFromStarvingResults() {
        ready();
        properties.setTopK(2);
        var child1 = new KnowledgeVectorSearchService.Hit("c1", "doc1", "kb", "child one text", .1, "Doc1", "txt");
        var child2 = new KnowledgeVectorSearchService.Hit("c2", "doc1", "kb", "child two text", .15, "Doc1", "txt");
        var other = new KnowledgeVectorSearchService.Hit("c3", "doc2", "kb", "distinct other doc", .2, "Doc2", "txt");
        var parent = new KnowledgeVectorSearchService.Hit("p1", "doc1", "kb", "full parent context", .1, "Doc1", "txt",
                List.of(), "vector", null, List.of("c1", "c2"), List.of("p1"));
        when(search.search("server-space", vector, 30)).thenReturn(List.of(child1, child2, other));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.95),
                new ConfiguredReranker.Rank(1, 0.90),
                new ConfiguredReranker.Rank(2, 0.80)));
        when(search.expand(eq("server-space"), anyList())).thenReturn(List.of(parent, other));

        var result = retrieve("kb", "question");
        assertEquals(List.of("p1", "c3"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    private List<RagEvidence> retrieve(String kbId, String... questions) {
        return service.retrieveRouted(List.of(new RagRetrievalService.Target(kbId, List.of(questions), 0)), () -> false);
    }

    private List<KnowledgeVectorSearchService.Hit> hits(List<RagEvidence> result) {
        return result.stream().map(item -> ((RagEvidence.Vector) item).hit()).toList();
    }

}
