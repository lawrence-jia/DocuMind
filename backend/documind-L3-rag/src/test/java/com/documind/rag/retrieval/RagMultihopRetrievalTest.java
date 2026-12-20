package com.documind.rag.retrieval;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import com.documind.repository.rerank.JevDecisionClient;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

class RagMultihopRetrievalTest {

    @Test
    void agentPreviewUsesBoundedRecallAndPublicationChecksWithoutRanking() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var jev = mock(JevDecisionClient.class);
        var props = new RagChatProperties();
        props.setTopK(2);
        props.setMultihopExpansionEnabled(true);
        props.setPreRerankExpansionEnabled(true);
        var service = new RagRetrievalService(catalog, mock(EmbeddingService.class), search, props,
                reranker, Optional.of(jev), null, Optional.empty());
        var asOf = java.time.OffsetDateTime.now();
        when(catalog.requireReady("kb")).thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Library", "col", null, false, true));
        var one = new KnowledgeVectorSearchService.Hit("c1", "d1", "kb", "q one", .01, "One", "txt");
        var two = new KnowledgeVectorSearchService.Hit("c2", "d2", "kb", "q two", .02, "Two", "txt");
        var three = new KnowledgeVectorSearchService.Hit("c3", "d3", "kb", "q three", .03, "Three", "txt");
        when(search.searchKeywords("col", "q", 10, asOf)).thenReturn(List.of(one, two, three));
        when(search.expand(eq("col"), anyList(), eq(asOf))).thenAnswer(c -> c.getArgument(1));
        when(search.retainCurrent(eq("col"), anyList(), eq(asOf))).thenAnswer(c -> c.getArgument(1));

        var hits = service.preview(List.of("kb"), "q", 4, () -> false, asOf);
        assertEquals(2, hits.size());
        verify(search).retainCurrent(eq("col"), anyList(), eq(asOf));
        verify(search, never()).searchEntities(anyString(), anyString(), anyInt(), any());
        verifyNoInteractions(reranker, jev);
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> service.preview(List.of("kb"), "q", 4, () -> true, asOf));
    }

    @Test
    void multihopExpansionPullsSecondHopEvidenceAndReranksMergedPool() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var props = new RagChatProperties();
        props.setTopK(2);
        props.setMultihopExpansionEnabled(true);
        props.setMultihopMaxHops(1);

        var service =
                new RagRetrievalService(
                        catalog, embeddings, search, props, reranker);
        var scope =
                new KnowledgeBaseCatalog.Scope("kb", "Library", "col", null, false, true);
        when(catalog.requireReady("kb")).thenReturn(scope);
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(c -> c.getArgument(1));
        when(search.retainCurrent(anyString(), anyList(), any(java.time.OffsetDateTime.class)))
                .thenAnswer(c -> c.getArgument(1));

        var hop0 =
                new KnowledgeVectorSearchService.Hit(
                        "c1", "doc1", "kb", "Project Orion was founded by Helena Vance", null,
                        "Doc1", "md", List.of(), "keyword", 0.8, List.of("c1"), List.of("c1"));
        var hop1 =
                new KnowledgeVectorSearchService.Hit(
                        "c2", "doc2", "kb", "Helena Vance graduated from ETH Zurich in 1998", null,
                        "Doc2", "md", List.of(), "keyword_expansion", 0.9, List.of("c2"), List.of("c2"));

        when(search.searchKeywords(eq("col"), eq("Where did the founder of Project Orion graduate?"), eq(30), any(java.time.OffsetDateTime.class)))
                .thenReturn(List.of(hop0));
        when(search.expandByTerms(eq("col"), anyString(), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class)))
                .thenReturn(List.of(hop1));
        when(reranker.rank(anyString(), eq(List.of("Doc1\n" + hop0.content(), "Doc2\n" + hop1.content()))))
                .thenReturn(List.of(new ConfiguredReranker.Rank(1, 0.95), new ConfiguredReranker.Rank(0, 0.85)));

        var result =
                service.retrieveRouted(
                        List.of(
                                new RagRetrievalService.Target(
                                        "kb",
                                        List.of("Where did the founder of Project Orion graduate?"),
                                        2)),
                        () -> false);

        assertEquals(2, result.size());
        assertEquals("c2", ((RagEvidence.Vector) result.get(0)).hit().chunkId());
        assertEquals("c1", ((RagEvidence.Vector) result.get(1)).hit().chunkId());
    }

    @Test
    void jevContextualScoringPassesPreviousEvidenceAndFallsBackOnError() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var jev = mock(JevDecisionClient.class);
        var props = new RagChatProperties();
        props.setTopK(2);

        when(jev.isEnabled()).thenReturn(true);
        when(catalog.requireReady("kb"))
                .thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Library", "col", null, false, true));
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(c -> c.getArgument(1));
        when(search.retainCurrent(anyString(), anyList(), any(java.time.OffsetDateTime.class)))
                .thenAnswer(c -> c.getArgument(1));

        var hop0 =
                new KnowledgeVectorSearchService.Hit(
                        "c1", "doc1", "kb", "Seed passage one", null, "Doc1", "md",
                        List.of(), "keyword", 0.8, List.of("c1"), List.of("c1"));
        var hop1 =
                new KnowledgeVectorSearchService.Hit(
                        "c2", "doc2", "kb", "Second hop answer passage", null, "Doc2", "md",
                        List.of(), "keyword_expansion", 0.9, List.of("c2"), List.of("c2"));

        when(search.searchKeywords(eq("col"), eq("q"), eq(30), any(java.time.OffsetDateTime.class))).thenReturn(List.of(hop0));
        when(search.expandByTerms(eq("col"), anyString(), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class)))
                .thenReturn(List.of(hop1));
        when(jev.scoreWithContext(eq("q"), anyList(), argThat(ev -> ev.size() == 1)))
                .thenThrow(new IllegalStateException("JEV timeout"));
        when(reranker.rank(eq("q"), eq(List.of("Doc1\n" + hop0.content(), "Doc2\n" + hop1.content()))))
                .thenReturn(List.of(new ConfiguredReranker.Rank(1, 0.9), new ConfiguredReranker.Rank(0, 0.7)));

        var service =
                new RagRetrievalService(
                        catalog, embeddings, search, props, reranker, Optional.of(jev), null, Optional.empty());

        var result =
                service.retrieveRouted(
                        List.of(new RagRetrievalService.Target("kb", List.of("q"), 2)),
                        () -> false);

        assertEquals(2, result.size());
        assertEquals("c2", ((RagEvidence.Vector) result.get(0)).hit().chunkId());
        verify(jev).scoreWithContext(eq("q"), anyList(), argThat(ev -> ev.size() == 1));
        verify(reranker).rank(eq("q"), eq(List.of("Doc1\n" + hop0.content(), "Doc2\n" + hop1.content())));
    }

    @Test
    void disablingMultihopSkipsBridgeTermExpansion() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var props = new RagChatProperties();
        props.setMultihopExpansionEnabled(false);

        when(catalog.requireReady("kb"))
                .thenReturn(new KnowledgeBaseCatalog.Scope("kb", "Library", "col", null, false, true));
        when(search.expand(anyString(), anyList(), any(java.time.OffsetDateTime.class))).thenAnswer(c -> c.getArgument(1));
        when(search.retainCurrent(anyString(), anyList(), any(java.time.OffsetDateTime.class)))
                .thenAnswer(c -> c.getArgument(1));
        when(search.searchKeywords(eq("col"), eq("q"), eq(30), any(java.time.OffsetDateTime.class)))
                .thenReturn(
                        List.of(
                                new KnowledgeVectorSearchService.Hit(
                                        "c1", "doc1", "kb", "only hit", null, "Doc1", "md",
                                        List.of(), "keyword", 0.8, List.of("c1"), List.of("c1"))));

        var service =
                new RagRetrievalService(
                        catalog, embeddings, search, props, reranker);
        service.retrieveRouted(
                List.of(new RagRetrievalService.Target("kb", List.of("q"), 5)), () -> false);

        verify(search, never()).expandByTerms(anyString(), anyString(), anyList(), anySet(), anyInt(), anyInt(), any(java.time.OffsetDateTime.class));
    }
}
