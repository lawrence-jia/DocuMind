package com.documind.rag.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.service.KbTermExpansionService;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.dao.mapper.QueryTermMappingMapper;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import com.documind.repository.rerank.JevDecisionClient;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

class QueryTermNormalizerExpansionTest {

    @Test
    void expandBidirectionalMatchesBothDirectionsWithAsciiWordBoundaries() {
        var mapper = mock(QueryTermMappingMapper.class);
        when(mapper.selectEnabledGlobalRules())
                .thenReturn(
                        List.of(
                                new QueryTermMappingMapper.Rule("k8s", "Kubernetes"),
                                new QueryTermMappingMapper.Rule("RAG", "检索增强生成")));
        var normalizer = new QueryTermNormalizer(mapper);

        assertEquals(List.of("Kubernetes"), normalizer.expandBidirectional("k8s 集群怎么部署"));
        assertEquals(List.of("k8s"), normalizer.expandBidirectional("Kubernetes 集群怎么部署"));
        assertEquals(List.of("检索增强生成"), normalizer.expandBidirectional("什么是 RAG 架构"));
        assertEquals(List.of("RAG"), normalizer.expandBidirectional("检索增强生成的原理"));

        // Word-boundary safety: "storage" must NOT trigger "RAG"
        assertTrue(normalizer.expandBidirectional("object storage performance").isEmpty());
    }

    @Test
    void expandBidirectionalUsesKbScopedRulesWhenKbIdProvided() {
        var mapper = mock(QueryTermMappingMapper.class);
        when(mapper.selectEnabledRulesForKb("kb-2"))
                .thenReturn(List.of(new QueryTermMappingMapper.Rule("TP", "Tensor Parallel")));
        var normalizer = new QueryTermNormalizer(mapper);

        assertEquals(List.of("Tensor Parallel"), normalizer.expandBidirectional("kb-2", "TP config"));
        verify(mapper).selectEnabledRulesForKb("kb-2");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ragRetrievalServiceUsesTable2InFirstPassAndTriggersTable1OnSmallRecall() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var mapper = mock(QueryTermMappingMapper.class);
        var termExpansion = mock(KbTermExpansionService.class);

        var scope = new KnowledgeBaseCatalog.Scope("kb-1", "KB", "col-1", "embed-1", true, true);
        when(catalog.requireReady("kb-1")).thenReturn(scope);
        when(embeddings.embed(anyString(), eq("embed-1"))).thenReturn(List.of(1.0f, 0.0f));
        when(search.search(eq("col-1"), any(), anyInt())).thenReturn(List.of());
        when(mapper.selectEnabledRulesForKb("kb-1"))
                .thenReturn(List.of(new QueryTermMappingMapper.Rule("k8s", "Kubernetes")));
        when(termExpansion.expandQueryTerms(eq("col-1"), eq("embed-1"), anyString(), anyDouble(), anyInt()))
                .thenReturn(Map.of("deploy", 0.42));

        var hit =
                new KnowledgeVectorSearchService.Hit(
                        "c-1",
                        "d-1",
                        "kb-1",
                        "Kubernetes deployment guide",
                        null,
                        "k8s.md",
                        "md",
                        List.of(),
                        "keyword",
                        2.5,
                        List.of("c-1"),
                        List.of("c-1"));
        var rescued =
                new KnowledgeVectorSearchService.Hit(
                        "c-2",
                        "d-2",
                        "kb-1",
                        "Rescued rollout document",
                        null,
                        "rollout.md",
                        "md",
                        List.of(),
                        "keyword",
                        2.2,
                        List.of("c-2"),
                        List.of("c-2"));
        when(search.searchKeywordsExpanded(eq("col-1"), anyString(), anyMap(), anyInt()))
                .thenReturn(List.of(hit), List.of(rescued));
        when(search.searchEntities(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(search.expand(anyString(), anyList())).thenAnswer(inv -> inv.getArgument(1));

        var props = new RagChatProperties();
        props.setMultihopExpansionEnabled(false);
        props.setDppDiversityEnabled(false);

        var service =
                new RagRetrievalService(
                        catalog,
                        embeddings,
                        search,
                        props,
                        reranker,
                        Optional.empty(),
                        Optional.of(new QueryTermNormalizer(mapper)),
                        Optional.of(termExpansion));

        var result =
                service.retrieveRouted(
                        List.of(new RagRetrievalService.Target("kb-1", List.of("k8s deploying"), 5)),
                        () -> false);
        assertEquals(2, result.size());

        ArgumentCaptor<Map<String, Double>> captor = ArgumentCaptor.forClass(Map.class);
        verify(search, times(2))
                .searchKeywordsExpanded(eq("col-1"), eq("k8s deploying"), captor.capture(), anyInt());
        List<Map<String, Double>> capturedMaps = captor.getAllValues();
        assertEquals(Map.of("Kubernetes", 0.70), capturedMaps.get(0));
        assertEquals(Map.of("deploy", 0.42), capturedMaps.get(1));
    }

    @Test
    void ragRetrievalServiceSkipsTable1WhenJevConfidenceIsHigh() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var jev = mock(JevDecisionClient.class);
        var mapper = mock(QueryTermMappingMapper.class);
        var termExpansion = mock(KbTermExpansionService.class);

        when(jev.isEnabled()).thenReturn(true);
        var scope = new KnowledgeBaseCatalog.Scope("kb-1", "KB", "col-1", "embed-1", true, true);
        when(catalog.requireReady("kb-1")).thenReturn(scope);
        when(embeddings.embed(anyString(), eq("embed-1"))).thenReturn(List.of(1.0f, 0.0f));
        var vecHits =
                List.of(
                        new KnowledgeVectorSearchService.Hit("v-1", "d-1", "kb-1", "strong match 1", 0.25, "Doc1", "md"),
                        new KnowledgeVectorSearchService.Hit("v-2", "d-2", "kb-1", "strong match 2", 0.30, "Doc2", "md"),
                        new KnowledgeVectorSearchService.Hit("v-3", "d-3", "kb-1", "strong match 3", 0.35, "Doc3", "md"));
        when(search.search(eq("col-1"), any(), anyInt())).thenReturn(vecHits);
        when(mapper.selectEnabledRulesForKb("kb-1")).thenReturn(List.of());
        when(search.searchKeywords(eq("col-1"), anyString(), anyInt())).thenReturn(List.of());
        when(search.searchEntities(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(search.expand(anyString(), anyList())).thenAnswer(inv -> inv.getArgument(1));
        when(jev.scoreWithContext(anyString(), anyList(), anyList()))
                .thenReturn(
                        List.of(
                                new ConfiguredReranker.Rank(0, 0.80),
                                new ConfiguredReranker.Rank(1, 0.60),
                                new ConfiguredReranker.Rank(2, 0.40)));

        var props = new RagChatProperties();
        props.setMultihopExpansionEnabled(false);
        props.setDppDiversityEnabled(false);

        var service =
                new RagRetrievalService(
                        catalog,
                        embeddings,
                        search,
                        props,
                        reranker,
                        Optional.of(jev),
                        Optional.of(new QueryTermNormalizer(mapper)),
                        Optional.of(termExpansion));

        service.retrieveRouted(
                List.of(new RagRetrievalService.Target("kb-1", List.of("primary q", "rewritten q"), 5)),
                () -> false);
        verifyNoInteractions(termExpansion);
    }

    @Test
    void ragRetrievalServiceTriggersTable1FallbackWhenJevConfidenceIsLow() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var embeddings = mock(EmbeddingService.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var reranker = mock(ConfiguredReranker.class);
        var jev = mock(JevDecisionClient.class);
        var mapper = mock(QueryTermMappingMapper.class);
        var termExpansion = mock(KbTermExpansionService.class);

        when(jev.isEnabled()).thenReturn(true);
        var scope = new KnowledgeBaseCatalog.Scope("kb-1", "KB", "col-1", "embed-1", true, true);
        when(catalog.requireReady("kb-1")).thenReturn(scope);
        when(embeddings.embed(anyString(), eq("embed-1"))).thenReturn(List.of(1.0f, 0.0f));
        var initialVecs =
                List.of(
                        new KnowledgeVectorSearchService.Hit("v-1", "d-1", "kb-1", "weak match 1", 0.55, "Doc1", "md"),
                        new KnowledgeVectorSearchService.Hit("v-2", "d-2", "kb-1", "weak match 2", 0.58, "Doc2", "md"),
                        new KnowledgeVectorSearchService.Hit("v-3", "d-3", "kb-1", "weak match 3", 0.60, "Doc3", "md"));
        when(search.search(eq("col-1"), any(), anyInt())).thenReturn(initialVecs);
        when(mapper.selectEnabledRulesForKb("kb-1")).thenReturn(List.of());
        when(search.searchKeywords(eq("col-1"), anyString(), anyInt())).thenReturn(List.of());
        when(search.searchEntities(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(search.expand(anyString(), anyList())).thenAnswer(inv -> inv.getArgument(1));

        var rescuedHit =
                new KnowledgeVectorSearchService.Hit(
                        "rescued-1",
                        "d-4",
                        "kb-1",
                        "Rescued bridge evidence",
                        null,
                        "Doc4",
                        "md",
                        List.of(),
                        "keyword",
                        4.2,
                        List.of("rescued-1"),
                        List.of("rescued-1"));
        when(termExpansion.expandQueryTerms(eq("col-1"), eq("embed-1"), eq("low confidence q"), anyDouble(), anyInt()))
                .thenReturn(Map.of("bridge", 0.42));
        when(search.searchKeywordsExpanded(eq("col-1"), eq("low confidence q"), eq(Map.of("bridge", 0.42)), anyInt()))
                .thenReturn(List.of(rescuedHit));

        when(jev.scoreWithContext(anyString(), anyList(), anyList()))
                .thenReturn(
                        List.of(
                                new ConfiguredReranker.Rank(0, 0.20),
                                new ConfiguredReranker.Rank(1, 0.15),
                                new ConfiguredReranker.Rank(2, 0.10)),
                        List.of(
                                new ConfiguredReranker.Rank(3, 0.92),
                                new ConfiguredReranker.Rank(0, 0.20),
                                new ConfiguredReranker.Rank(1, 0.15)));

        var props = new RagChatProperties();
        props.setMultihopExpansionEnabled(false);
        props.setDppDiversityEnabled(false);

        var service =
                new RagRetrievalService(
                        catalog,
                        embeddings,
                        search,
                        props,
                        reranker,
                        Optional.of(jev),
                        Optional.of(new QueryTermNormalizer(mapper)),
                        Optional.of(termExpansion));

        var result =
                service.retrieveRouted(
                        List.of(new RagRetrievalService.Target("kb-1", List.of("low confidence q"), 5)),
                        () -> false);

        verify(termExpansion)
                .expandQueryTerms(eq("col-1"), eq("embed-1"), eq("low confidence q"), anyDouble(), anyInt());
        verify(search)
                .searchKeywordsExpanded(eq("col-1"), eq("low confidence q"), eq(Map.of("bridge", 0.42)), anyInt());
        assertFalse(result.isEmpty());
        assertEquals("rescued-1", ((RagEvidence.Vector) result.get(0)).hit().chunkId());
    }
}
