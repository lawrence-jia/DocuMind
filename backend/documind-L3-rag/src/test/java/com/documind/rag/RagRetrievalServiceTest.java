package com.documind.rag;

import com.documind.kb.service.*;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.repository.rerank.ConfiguredReranker;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagRetrievalServiceTest {
    @org.junit.jupiter.api.BeforeEach
    void keepCurrentEvidenceByDefault() {
        when(search.retainCurrent(anyString(), anyList(), any(java.time.OffsetDateTime.class)))
                .thenAnswer(call -> call.getArgument(1));
    }

    @Test void keywordOnlyKnowledgeBasesNeverRequestAnEmbeddingModel() {
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(call -> call.getArgument(1));
        when(search.searchKeywords(eq("server-space"), eq("question"), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(new KnowledgeVectorSearchService.Hit("text", "doc", "kb", "keyword evidence", null, "Title", "txt", List.of(), "keyword", .5, List.of("text"), List.of("text"))));
        assertFalse(retrieve("kb", "question").isEmpty());
        verifyNoInteractions(embeddings);
        verify(search, never()).search(anyString(), any(), anyInt(), any(java.time.OffsetDateTime.class));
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
        properties.setMinimalAgentEnabled(false);
        properties.setTopK(5);
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(call->call.getArgument(1));
        when(catalog.requireReady("kb")).thenReturn(scope);
        when(embeddings.embed("question", "kb-model")).thenReturn(List.of(1f, 2f));
    }
    @Test void usesServerScopeAndKbModelAndFiltersByDistance() {
        ready();
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "near", 0.1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "far", 0.85, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("c", "doc", "kb", "invalid", Double.NaN, "指南.pdf", "pdf")));
        var result = retrieve("kb", "question");
        assertEquals(List.of("a"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(embeddings).embed("question", "kb-model"); verify(search).search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class));
    }
    @Test void multipleQuestionsAreDeduplicatedAndRankedByDistance() {
        ready();
        when(embeddings.embed("second", "kb-model")).thenReturn(List.of(2f, 3f));
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "a", .3, "指南.pdf", "pdf")));
        when(search.search(eq("server-space"), eq(new float[]{2, 3}), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(
                new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "a", .1, "指南.pdf", "pdf"),
                new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "b", .2, "指南.pdf", "pdf")));
        var result = retrieve("kb", "question", "second");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        assertEquals(.1, hits(result).get(0).distance());
    }
    @Test void keywordAndDenseVotesFuseBeforeRerankAndContextExpansion() {
        ready();var a=new KnowledgeVectorSearchService.Hit("a","doc","kb","alpha",.1,"Title","txt");var b=new KnowledgeVectorSearchService.Hit("b","doc","kb","beta",.2,"Title","txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a,b));
        when(search.searchKeywords(eq("server-space"), eq("question"), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(new KnowledgeVectorSearchService.Hit("b","doc","kb","beta",null,"Title","txt",List.of(),"keyword",.5,List.of("b"),List.of("b"))));

        when(reranker.rank(eq("question"),anyList())).thenReturn(List.of(new com.documind.repository.rerank.ConfiguredReranker.Rank(1,.99),new com.documind.repository.rerank.ConfiguredReranker.Rank(0,.30)));
        var result=retrieve("kb","question");assertEquals(List.of("a","b"),hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        var order=inOrder(reranker,search);order.verify(search).search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class));order.verify(search).searchKeywords(eq("server-space"), eq("question"), eq(30), any(java.time.OffsetDateTime.class));order.verify(reranker).rank(eq("question"),eq(List.of("Title\nbeta","Title\nalpha")));order.verify(search).expand(eq("server-space"), anyList(), any(java.time.OffsetDateTime.class));
    }
    @Test void authorityBreaksNearTiesWithoutOverridingStrongRelevanceAndBindsPromptVersion() {
        ready();
        var strong = governed("strong", 4, 70L, .05);
        var lowerTier = governed("lower", 4, 71L, .10);
        var higherTier = governed("higher", 1, 72L, .11);
        when(search.search(eq("server-space"), eq(vector), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of(strong, lowerTier, higherTier));
        when(reranker.rank("question", List.of("Title\nstrong", "Title\nlower", "Title\nhigher"))).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, .95),
                new ConfiguredReranker.Rank(1, .60),
                new ConfiguredReranker.Rank(2, .60)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("strong", "higher", "lower"),
                hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        var prepared = new com.documind.rag.prompt.RagPromptBuilder(
                properties, new com.fasterxml.jackson.databind.ObjectMapper())
                .build("question", result, null, List.of(), null);
        var citation = prepared.citations().get(1);
        assertEquals(72L, citation.publishedParseVersion());
        assertEquals(1, citation.authorityTier());
        assertEquals("2026<&", citation.versionLabel());
        assertTrue(prepared.messages().get(1).content().contains(
                "published_parse_version=\"72\" authority_tier=\"1\" version_label=\"2026&lt;&amp;\""));
    }

    @Test void rechecksVersionsAfterContextExpansionUsingTheOriginalRecallTime() {
        ready();
        var retired = governed("retired", 1, 3L, .05);
        var current = governed("current", 2, 4L, .10);
        var time = org.mockito.ArgumentCaptor.forClass(OffsetDateTime.class);
        when(search.search(eq("server-space"), eq(vector), eq(30), time.capture()))
                .thenReturn(List.of(retired, current));
        when(search.retainCurrent(eq("server-space"), eq(List.of(retired, current)), any(OffsetDateTime.class)))
                .thenReturn(List.of(current));

        assertEquals(List.of(current), hits(retrieve("kb", "question")));
        var order = inOrder(search);
        order.verify(search).expand(eq("server-space"), eq(List.of(retired, current)), eq(time.getValue()));
        order.verify(search).retainCurrent(eq("server-space"), eq(List.of(retired, current)), eq(time.getValue()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void recallsOnceAfterPublicationDriftAndOnlyReturnsRevalidatedEvidence(boolean stableOnRetry) {
        ready();
        var old = new KnowledgeVectorSearchService.Hit("old", "doc", "kb", "old body", .1, "Title", "txt",
                List.of(), "vector", null, List.of("old"), List.of("old"), 2, null, null, null, 1L);
        var current = new KnowledgeVectorSearchService.Hit("new", "doc", "kb", "new body", .1, "Title", "txt",
                List.of(), "vector", null, List.of("new"), List.of("new"), 2, null, null, null, 2L);
        when(search.search(eq("server-space"), eq(vector), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of(old), List.of(current));
        when(search.retainCurrent(eq("server-space"), eq(List.of(old)), any(OffsetDateTime.class)))
                .thenReturn(List.of());
        when(search.retainCurrent(eq("server-space"), eq(List.of(current)), any(OffsetDateTime.class)))
                .thenReturn(stableOnRetry ? List.of(current) : List.of());
        when(search.hasPublishedVersionDrift(eq("server-space"), anyList(), any(OffsetDateTime.class)))
                .thenReturn(true);

        var result = retrieve("kb", "question");

        assertEquals(stableOnRetry ? List.of(current) : List.of(), hits(result));
        var time = org.mockito.ArgumentCaptor.forClass(OffsetDateTime.class);
        var order = inOrder(search);
        order.verify(search).search(eq("server-space"), eq(vector), eq(30), time.capture());
        order.verify(search).retainCurrent("server-space", List.of(old), time.getValue());
        order.verify(search).hasPublishedVersionDrift("server-space", List.of(old), time.getValue());
        order.verify(search).search(eq("server-space"), eq(vector), eq(30), eq(time.getValue()));
        order.verify(search).retainCurrent("server-space", List.of(current), time.getValue());
        verify(search, times(2)).search(eq("server-space"), eq(vector), eq(30), any(OffsetDateTime.class));
        verify(embeddings).embed("question", "kb-model");
    }

    @Test void checksFeedbackAndOrdinaryEvidenceAgainstTheSamePublishedSnapshot() {
        ready();
        var feedback = mock(RetrievalPatchService.class);
        var kinds = List.of(RetrievalPatchService.Kind.question);
        var current = new KnowledgeVectorSearchService.Hit("new", "doc", "kb", "new evidence", .05,
                "Title", "txt", List.of(), "vector", null, List.of("new"), List.of("new"),
                2, null, null, null, 2L);
        var oldPatch = new KnowledgeVectorSearchService.Hit("old", "doc", "kb", "old evidence", null,
                "Title", "txt", List.of(Map.of("patchId", "patch")), "feedback_question", 1.0,
                List.of("old"), List.of("old"), 2, null, null, null, 1L);
        when(search.search(eq("server-space"), eq(vector), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of(current));
        when(feedback.search(eq("kb"), eq("question"), eq(kinds), isNull(), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of(oldPatch));
        when(feedback.validIds(eq("kb"), eq(Set.of("patch")), isNull(), any(OffsetDateTime.class)))
                .thenReturn(Set.of("patch"));
        when(search.retainCurrent(eq("server-space"), argThat(items -> items != null && items.size() == 2),
                any(OffsetDateTime.class))).thenReturn(List.of(current));

        var retrieval = new RagRetrievalService(catalog, embeddings, search, properties, reranker, feedback);
        var result = retrieval.retrieveRouted(
                List.of(new RagRetrievalService.Target("kb", List.of("question"), 0)),
                () -> false, kinds, null, null);
        assertEquals(List.of(current), hits(result));
        var order = inOrder(feedback, search);
        var time = org.mockito.ArgumentCaptor.forClass(OffsetDateTime.class);
        order.verify(feedback).validIds(eq("kb"), eq(Set.of("patch")), isNull(), time.capture());
        order.verify(search).retainCurrent(eq("server-space"),
                argThat(items -> items.containsAll(List.of(current, oldPatch))), eq(time.getValue()));
    }

    private static KnowledgeVectorSearchService.Hit governed(String id, int tier, long version, double distance) {
        return new KnowledgeVectorSearchService.Hit(id, id, "kb", id, distance, "Title", "txt", List.of(),
                "vector", null, List.of(id), List.of(id), tier, "2026<&",
                OffsetDateTime.parse("2026-12-01T00:00:00Z"), null, version);
    }

    @Test void missingKbStopsBeforeModelAndDatabaseSearch() {
        when(catalog.requireReady("missing")).thenThrow(new IllegalArgumentException("not ready"));
        assertThrows(RuntimeException.class, () -> retrieve("missing", "question"));
        verifyNoInteractions(embeddings, search);
    }
    @Test void infrastructureErrorIsNotConvertedToNoEvidence() {
        ready(); when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenThrow(new IllegalStateException("DB unavailable"));
        assertThrows(IllegalStateException.class, () -> retrieve("kb", "question"));
    }
    @Test void emptyResultIsAnExplicitBusinessBranch() {
        ready(); when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of());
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
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(first));
        when(search.search(eq("other-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(other));
        when(reranker.rank("question", List.of("A\nalpha", "B\nbeta"))).thenReturn(
                List.of(new ConfiguredReranker.Rank(1, .8), new ConfiguredReranker.Rank(0, .4)));
        var targets = List.of(new RagRetrievalService.Target("kb", List.of("question"), 5),
                new RagRetrievalService.Target("second", List.of("question"), 5));
        var result = service.retrieveRouted(targets, () -> false);
        assertEquals(List.of("second", "kb"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::kbId).toList());
        verify(embeddings, times(1)).embed("question", "kb-model");
        var order = inOrder(reranker, search);
        order.verify(reranker).rank("question", List.of("A\nalpha", "B\nbeta"));
        order.verify(search).expand(eq("other-space"), eq(List.of(other)), any(java.time.OffsetDateTime.class));
        order.verify(search).expand(eq("server-space"), eq(List.of(first)), any(java.time.OffsetDateTime.class));
    }

    @Test void multihopGateSkipsExpansionWhenSingleQuestionTopScoreMeetsThreshold() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.90),
                new ConfiguredReranker.Rank(1, 0.20)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(search, never()).expandByTerms(anyString(), anyString(), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class));
        verify(reranker, times(1)).rank(eq("question"), anyList());
    }

    @Test void multihopGateRunsExpansionWhenTopScoreBelowThreshold() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        var hop2 = new KnowledgeVectorSearchService.Hit("c", "doc2", "kb", "gamma bridge", null, "Bridge", "txt",
                List.of(), "keyword", .8, List.of("c"), List.of("c"));
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, b));
        when(search.expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class)))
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
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class));
        verify(reranker, times(2)).rank(eq("question"), anyList());
    }

    @Test void multihopGateDoesNotSkipWhenMultipleSubQuestionsPresent() {
        ready();
        when(embeddings.embed("second", "kb-model")).thenReturn(List.of(2f, 3f));
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a));
        when(search.search(eq("server-space"), eq(new float[]{2, 3}), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(b));
        when(reranker.rank(eq("question\nsecond"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.95),
                new ConfiguredReranker.Rank(1, 0.50)));

        retrieve("kb", "question", "second");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question second"), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class));
    }

    @Test void multihopGateDoesNotSkipOnSyntheticFallbackScoreOrWhenGateDisabled() {
        ready();
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha", .1, "Title", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta", .2, "Title", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of());

        retrieve("kb", "question");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class));

        reset(search, reranker);
        ready();
        properties.setMultihopSkipThreshold(0.0);
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, b));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.99),
                new ConfiguredReranker.Rank(1, 0.10)));

        retrieve("kb", "question");
        verify(search, times(1)).expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class));
    }

    @Test void weightedRrfPrioritizesVectorOverKeywordAtEqualRank() {
        ready();
        var denseOnly = new KnowledgeVectorSearchService.Hit("v1", "doc1", "kb", "dense hit", .1, "A", "txt");
        var kwOnly = new KnowledgeVectorSearchService.Hit("k1", "doc2", "kb", "keyword hit", null, "B", "txt",
                List.of(), "keyword", .9, List.of("k1"), List.of("k1"));
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(denseOnly));
        when(search.searchKeywords(eq("server-space"), eq("question"), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(kwOnly));

        var result = retrieve("kb", "question");
        assertEquals(List.of("v1", "k1"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void lowRecallTriggersWeKnoraLocalKeywordQueryExpansion() {
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(call -> call.getArgument(1));
        when(search.searchKeywords(eq("server-space"), eq("什么是特殊教育需要"), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of());
        var recovered = new KnowledgeVectorSearchService.Hit("p70", "doc", "kb", "特殊教育需求说明", null, "Title", "txt",
                List.of(), "keyword", .8, List.of("p70"), List.of("p70"));
        when(search.searchKeywords(eq("server-space"), eq("特殊教育需要"), eq(60), any(java.time.OffsetDateTime.class))).thenReturn(List.of(recovered));

        var result = retrieve("kb", "什么是特殊教育需要");
        assertEquals(List.of("p70"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(search).searchKeywords(eq("server-space"), eq("特殊教育需要"), eq(60), any(java.time.OffsetDateTime.class));
    }

    @Test void sufficientInitialRecallSkipsWeKnoraQueryExpansion() {
        properties.setTopK(5);
        properties.setEmbeddingTopK(5);
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Text library", "server-space", null, false, true));
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(call -> call.getArgument(1));
        var fiveHits = java.util.stream.IntStream.range(0, 5)
                .mapToObj(i -> new KnowledgeVectorSearchService.Hit("c" + i, "doc", "kb", "content " + i, null, "Title", "txt",
                        List.of(), "keyword", .9 - i * 0.1, List.of("c" + i), List.of("c" + i)))
                .toList();
        when(search.searchKeywords(eq("server-space"), eq("什么是特殊教育需要"), eq(5), any(java.time.OffsetDateTime.class))).thenReturn(fiveHits);

        var result = retrieve("kb", "什么是特殊教育需要");
        assertEquals(5, result.size());
        verify(search, never()).searchKeywords(eq("server-space"), eq("特殊教育需要"), anyInt(), any(java.time.OffsetDateTime.class));
    }

    @Test void rerankThresholdDegradesAndRejectsAllLowScores() {
        ready();
        properties.setRerankThreshold(0.20);
        properties.setRerankFallbackMinScore(0.15);
        properties.setRerankMinKeep(1);
        var a = new KnowledgeVectorSearchService.Hit("a", "doc", "kb", "alpha passage", .1, "A", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc", "kb", "beta passage", .2, "B", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, b));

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
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, dup, comp));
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
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(a, b));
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
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(child1, child2, other));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.95),
                new ConfiguredReranker.Rank(1, 0.90),
                new ConfiguredReranker.Rank(2, 0.80)));
        when(search.expand(eq("server-space"), anyList(), any(java.time.OffsetDateTime.class))).thenReturn(List.of(parent, other));

        var result = retrieve("kb", "question");
        assertEquals(List.of("p1", "c3"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void followUpExcludesPriorEvidenceBeforeReranking() {
        ready();
        var seen = new KnowledgeVectorSearchService.Hit("seen", "doc1", "kb", "old round0 text", .1, "Title", "txt");
        var fresh = new KnowledgeVectorSearchService.Hit("fresh", "doc2", "kb", "new bridge text", .2, "Title", "txt");
        var fresh2 = new KnowledgeVectorSearchService.Hit("fresh2", "doc3", "kb", "new bridge text 2", .3, "Title", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(java.time.OffsetDateTime.class)))
                .thenReturn(List.of(seen, fresh, fresh2));
        when(reranker.rank(eq("question"), eq(List.of("Title\nnew bridge text", "Title\nnew bridge text 2"))))
                .thenReturn(List.of(new ConfiguredReranker.Rank(0, 0.90), new ConfiguredReranker.Rank(1, 0.85)));

        var result = service.retrieveRouted(
                List.of(new RagRetrievalService.Target("kb", List.of("question"), 0)),
                () -> false,
                List.of(),
                null,
                null,
                null,
                List.of(new RagEvidence.Vector(seen)),
                "gap");

        assertEquals(List.of("fresh", "fresh2"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void applyWeKnoraThresholdTopsUpToMinKeepRespectingFallbackFloor() {
        ready();
        properties.setRerankThreshold(0.20);
        properties.setRerankMinKeep(3);
        properties.setRerankFallbackMinScore(0.05);
        properties.setRerankCliffRatio(0.0);
        properties.setMmrEnabled(false);
        var a = new KnowledgeVectorSearchService.Hit("a", "doc1", "kb", "alpha passage", .1, "A", "txt");
        var b = new KnowledgeVectorSearchService.Hit("b", "doc2", "kb", "beta passage", .2, "B", "txt");
        var c = new KnowledgeVectorSearchService.Hit("c", "doc3", "kb", "gamma passage", .3, "C", "txt");
        var d = new KnowledgeVectorSearchService.Hit("d", "doc4", "kb", "delta passage", .4, "D", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of(a, b, c, d));
        when(reranker.rank(eq("question"), anyList())).thenReturn(List.of(
                new ConfiguredReranker.Rank(0, 0.80),
                new ConfiguredReranker.Rank(1, 0.12),
                new ConfiguredReranker.Rank(2, 0.08),
                new ConfiguredReranker.Rank(3, 0.02)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "b", "c"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
    }

    @Test void preRerankExpansionInjectsBridgeHitsIntoSingleRerankPass() {
        ready();
        properties.setPreRerankExpansionEnabled(true);
        properties.setMultihopExpansionEnabled(false);
        properties.setAgenticRetrievalEnabled(true);
        var seed = new KnowledgeVectorSearchService.Hit("a", "doc1", "kb", "seed entity mention", .1, "DocA", "txt");
        var bridge = new KnowledgeVectorSearchService.Hit("b", "doc2", "kb", "bridge target answer", .2, "DocB", "txt");
        when(search.search(eq("server-space"), eq(vector), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of(seed));
        when(search.expandByTerms(eq("server-space"), eq("question"), anyList(), anySet(), anyInt(), anyInt(), any(OffsetDateTime.class)))
                .thenReturn(List.of(bridge));
        when(reranker.rank(eq("question"), eq(List.of("DocA\nseed entity mention", "DocB\nbridge target answer"))))
                .thenReturn(List.of(
                        new ConfiguredReranker.Rank(0, 0.90),
                        new ConfiguredReranker.Rank(1, 0.85)));

        var result = retrieve("kb", "question");
        assertEquals(List.of("a", "b"), hits(result).stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList());
        verify(reranker, times(1)).rank(eq("question"), eq(List.of("DocA\nseed entity mention", "DocB\nbridge target answer")));
    }

    private List<RagEvidence> retrieve(String kbId, String... questions) {
        return service.retrieveRouted(List.of(new RagRetrievalService.Target(kbId, List.of(questions), 0)), () -> false);
    }

    private List<KnowledgeVectorSearchService.Hit> hits(List<RagEvidence> result) {
        return result.stream().map(item -> ((RagEvidence.Vector) item).hit()).toList();
    }

}
