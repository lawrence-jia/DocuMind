package com.documind.rag.retrieval;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

class RagWeKnoraParityTest {

    private static Hit vecHit(String id, String content, double distance) {
        return new Hit(
                id,
                "doc-" + id,
                "kb",
                content,
                distance,
                "Doc-" + id,
                "md",
                List.of(),
                "vector",
                null,
                List.of(id),
                List.of(id));
    }

    private static Hit kwHit(String id, String content, double score) {
        return new Hit(
                id,
                "doc-" + id,
                "kb",
                content,
                null,
                "Doc-" + id,
                "md",
                List.of(),
                "keyword",
                score,
                List.of(id),
                List.of(id));
    }

    @Test
    void queryExpansionFiresWhenKeywordChannelIsSparseEvenIfVectorChannelIsFull() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var props = new RagChatProperties();
        props.setTopK(1);
        props.setQueryExpansionEnabled(true);
        props.setMultihopExpansionEnabled(false);
        props.setTermVectorExpansionEnabled(false);

        var service = new RagRetrievalService(catalog, embeddings, search, props, reranker);
        var scope = new KnowledgeBaseCatalog.Scope("kb", "Library", "col", "emb-model", true, true);
        when(catalog.requireReady("kb")).thenReturn(scope);
        when(embeddings.embed("emb-model", "What is emit_latency_ms replacement?"))
                .thenReturn(List.of(0.1f, 0.2f));

        // Vector channel is full (recallTopK = max(1*6, 30) = 30)
        var fullVector = new ArrayList<Hit>(30);
        for (int i = 0; i < 30; i++) {
            fullVector.add(vecHit("v" + i, "vector content " + i, 0.1 + i * 0.01));
        }
        when(search.search(eq("col"), any(float[].class), eq(30), any(OffsetDateTime.class)))
                .thenReturn(fullVector);

        // Primary keyword query returns 0 hits (< 30), expanded variant hits kw1
        when(search.searchKeywords(
                        eq("col"),
                        eq("What is emit_latency_ms replacement?"),
                        eq(30),
                        any(OffsetDateTime.class)))
                .thenReturn(List.of());
        when(search.searchKeywords(
                        eq("col"),
                        argThat(q -> !q.equals("What is emit_latency_ms replacement?")),
                        eq(60),
                        any(OffsetDateTime.class)))
                .thenReturn(List.of(kwHit("kw1", "emit_latency_ms replaced by token_emit_ms", 0.95)));
        when(search.searchEntities(eq("col"), anyString(), eq(30), any(OffsetDateTime.class)))
                .thenReturn(List.of());
        when(search.expand(anyString(), anyList(), any(OffsetDateTime.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(search.retainCurrent(anyString(), anyList(), any(OffsetDateTime.class)))
                .thenAnswer(inv -> inv.getArgument(1));

        when(reranker.rank(anyString(), anyList()))
                .thenAnswer(
                        inv -> {
                            List<String> passages = inv.getArgument(1);
                            for (int i = 0; i < passages.size(); i++) {
                                if (passages.get(i).contains("token_emit_ms")) {
                                    return List.of(new ConfiguredReranker.Rank(i, 0.96));
                                }
                            }
                            return List.of(new ConfiguredReranker.Rank(0, 0.50));
                        });

        var result =
                service.retrieveRouted(
                        List.of(
                                new RagRetrievalService.Target(
                                        "kb",
                                        List.of("What is emit_latency_ms replacement?"),
                                        1)),
                        () -> false);

        assertFalse(result.isEmpty());
        assertEquals("kw1", ((RagEvidence.Vector) result.get(0)).hit().chunkId());
        verify(search, atLeastOnce())
                .searchKeywords(
                        eq("col"),
                        argThat(q -> !q.equals("What is emit_latency_ms replacement?")),
                        eq(60),
                        any(OffsetDateTime.class));
    }

    @Test
    void highConfidenceCrossEncoderTop1IsAnchoredAgainstHigherRrfBaseScore() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var props = new RagChatProperties();
        props.setTopK(2);
        props.setQueryExpansionEnabled(false);
        props.setMultihopExpansionEnabled(false);
        props.setTermVectorExpansionEnabled(false);

        var service = new RagRetrievalService(catalog, embeddings, search, props, reranker);
        var scope = new KnowledgeBaseCatalog.Scope("kb", "Library", "col", "emb-model", true, true);
        when(catalog.requireReady("kb")).thenReturn(scope);
        when(embeddings.embed("emb-model", "q")).thenReturn(List.of(0.1f, 0.2f));

        // c0 ranks #1 in both vector & keyword (high RRF baseScore), c1 ranks lower in RRF
        var v0 = vecHit("c0", "generic discussion of latency", 0.05);
        var v1 = vecHit("c1", "exact replacement metric answer", 0.40);
        when(search.search(eq("col"), any(float[].class), anyInt(), any(OffsetDateTime.class)))
                .thenReturn(List.of(v0, v1));
        when(search.searchKeywords(eq("col"), eq("q"), anyInt(), any(OffsetDateTime.class)))
                .thenReturn(
                        List.of(
                                kwHit("c0", "generic discussion of latency", 0.95),
                                kwHit("c1", "exact replacement metric answer", 0.10)));
        when(search.searchEntities(eq("col"), anyString(), anyInt(), any(OffsetDateTime.class)))
                .thenReturn(List.of());
        when(search.expand(anyString(), anyList(), any(OffsetDateTime.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(search.retainCurrent(anyString(), anyList(), any(OffsetDateTime.class)))
                .thenAnswer(inv -> inv.getArgument(1));

        // Cross-Encoder gives c1 a clear win (0.92 vs 0.72, margin=0.20 >= 0.08)
        when(reranker.rank(anyString(), anyList()))
                .thenAnswer(
                        inv -> {
                            List<String> passages = inv.getArgument(1);
                            var ranks = new ArrayList<ConfiguredReranker.Rank>();
                            for (int i = 0; i < passages.size(); i++) {
                                double score =
                                        passages.get(i).contains("exact replacement") ? 0.92 : 0.72;
                                ranks.add(new ConfiguredReranker.Rank(i, score));
                            }
                            return ranks;
                        });

        var result =
                service.retrieveRouted(
                        List.of(new RagRetrievalService.Target("kb", List.of("q"), 2)),
                        () -> false);

        assertEquals(2, result.size());
        assertEquals("c1", ((RagEvidence.Vector) result.get(0)).hit().chunkId());
    }

    @Test
    void dynamicCliffCutoffPrunesTailNoiseWhileRespectingMinKeepFloor() {
        var props = new RagChatProperties();
        props.setRerankThreshold(0.20);
        props.setRerankCliffRatio(0.35);
        props.setRerankMinKeep(2);
        props.setRerankFallbackMinScore(0.15);

        var service =
                new RagRetrievalService(
                        mock(KnowledgeBaseCatalog.class),
                        mock(EmbeddingService.class),
                        mock(KnowledgeVectorSearchService.class),
                        props,
                        mock(ConfiguredReranker.class));

        // Case 1: 0.95 * 0.35 = 0.3325 -> keeps 0.95 and 0.85, prunes 0.25 and 0.22
        var case1 =
                service.applyWeKnoraThreshold(
                        List.of(
                                new ConfiguredReranker.Rank(0, 0.95),
                                new ConfiguredReranker.Rank(1, 0.85),
                                new ConfiguredReranker.Rank(2, 0.25),
                                new ConfiguredReranker.Rank(3, 0.22)));
        assertEquals(2, case1.size());
        assertEquals(List.of(0, 1), case1.stream().map(ConfiguredReranker.Rank::index).toList());

        // Case 2: Only 1 chunk above cliff (0.95), but minKeep=2 retains 0.25 as floor
        var case2 =
                service.applyWeKnoraThreshold(
                        List.of(
                                new ConfiguredReranker.Rank(0, 0.95),
                                new ConfiguredReranker.Rank(1, 0.25),
                                new ConfiguredReranker.Rank(2, 0.22)));
        assertEquals(2, case2.size());
        assertEquals(List.of(0, 1), case2.stream().map(ConfiguredReranker.Rank::index).toList());
    }

    @Test
    void mmrPinFirstPreservesAnchoredTop1EvenWhenSecondHasHigherScore() {
        var anchored = List.of("anchored-winner", "higher-base-score", "third");
        var scores = java.util.Map.of("anchored-winner", 0.70, "higher-base-score", 0.90, "third", 0.50);
        var selected = WeKnoraMmrSelector.select(
                anchored, scores::get, s -> s, 2, 0.7, true);
        assertEquals(List.of("anchored-winner", "higher-base-score"), selected);
    }
}
