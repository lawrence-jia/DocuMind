package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KbTermEmbeddingMapper;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.vector.config.RagVectorProperties;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class TermExpansionTablesTest {

    @Test
    void vocabularyExtractorSkipsShortAcronymsAndKeepsHighValueTerms() {
        assertFalse(KbTermVocabularyExtractor.isEligibleForVectorExpansion("k8s"));
        assertFalse(KbTermVocabularyExtractor.isEligibleForVectorExpansion("rag"));
        assertFalse(KbTermVocabularyExtractor.isEligibleForVectorExpansion("llm"));
        assertFalse(KbTermVocabularyExtractor.isEligibleForVectorExpansion("2026"));
        assertFalse(KbTermVocabularyExtractor.isEligibleForVectorExpansion("the"));

        assertTrue(KbTermVocabularyExtractor.isEligibleForVectorExpansion("kubernetes"));
        assertTrue(KbTermVocabularyExtractor.isEligibleForVectorExpansion("backpropagation"));
        assertTrue(KbTermVocabularyExtractor.isEligibleForVectorExpansion("人工智能"));
        assertTrue(KbTermVocabularyExtractor.isEligibleForVectorExpansion("向量检索"));

        List<String> queryTerms =
                KbTermVocabularyExtractor.extractEligibleQueryTerms(
                        "k8s kubernetes 人工智能 running 2026");
        assertTrue(queryTerms.contains("kubernetes"));
        assertTrue(queryTerms.contains("人工智能"));
        assertTrue(queryTerms.contains("running"));
        assertFalse(queryTerms.contains("k8s"));
        assertFalse(queryTerms.contains("2026"));
    }

    @Test
    void termEmbeddingServiceIndexesOnlyUnseenTermsAndDiscountsExpandedWeights() {
        var mapper = mock(KbTermEmbeddingMapper.class);
        var embeddingService = mock(EmbeddingService.class);
        var props = new RagVectorProperties();
        props.setDimension(3);

        var service = new KbTermEmbeddingService(mapper, embeddingService, props);

        var kb = new KnowledgeBaseDO();
        kb.setId("kb-1");
        kb.setCollectionName("col-1");
        kb.setEmbeddingModel("embed-model");

        var doc = new KnowledgeDocumentDO();
        doc.setId("doc-1");
        doc.setKbId("kb-1");
        doc.setDocName("kubernetes 部署");

        var chunk = new KnowledgeChunkDO();
        chunk.setChunkType("text");
        chunk.setContent("kubernetes container orchestration");

        when(mapper.findExistingTerms(eq("kb-1"), anyList())).thenReturn(List.of("kubernetes"));
        when(embeddingService.embedBatch(anyList(), eq("embed-model")))
                .thenAnswer(
                        inv -> {
                            List<String> batch = inv.getArgument(0);
                            return batch.stream().map(t -> List.of(1.0f, 0.0f, 0.0f)).toList();
                        });

        int indexed = service.indexDocumentTerms(doc, kb, List.of(chunk));
        assertTrue(indexed >= 2);
        verify(mapper).incrementDocFreq(eq("kb-1"), eq(List.of("kubernetes")));
        verify(mapper, never())
                .upsertTerm(eq("kb-1"), eq("col-1"), eq("kubernetes"), anyInt(), anyString());

        // Query expansion: returns discounted weight strictly < 0.5 and filters below minSimilarity
        when(mapper.searchSimilarTerms(eq("col-1"), anyString(), anyDouble(), eq("running"), anyInt()))
                .thenReturn(
                        List.of(
                                new KbTermEmbeddingMapper.SimilarTerm("run", 0.94, 5),
                                new KbTermEmbeddingMapper.SimilarTerm("walk", 0.72, 3)));
        Map<String, Double> expanded =
                service.expandQueryTerms("col-1", "embed-model", "running", 0.85, 4);
        assertEquals(1, expanded.size());
        assertTrue(expanded.containsKey("run"));
        assertTrue(expanded.get("run") > 0.40 && expanded.get("run") < 0.50);
    }

    @Test
    void autoAliasExtractorExtractsParentheticalPhrasesAndGlossaryTables() {
        String text =
                """
                本文介绍检索增强生成（RAG）与 Kubernetes (K8s) 的架构。
                Retrieval-Augmented Generation (RAG) 结合了外部知识库。
                公司内部《差旅报销细则》，简称报销。

                ## 术语表
                | 缩写 | 全称 |
                | --- | --- |
                | LLM | Large Language Model |
                """;
        var mappings = AutoTermAliasExtractor.extract("技术手册", List.of(text));

        assertTrue(
                mappings.stream()
                        .anyMatch(
                                m ->
                                        m.sourceTerm().equalsIgnoreCase("RAG")
                                                && m.targetTerm().equals("检索增强生成")));
        assertTrue(
                mappings.stream()
                        .anyMatch(
                                m ->
                                        m.sourceTerm().equalsIgnoreCase("K8s")
                                                && m.targetTerm().equalsIgnoreCase("Kubernetes")));
        assertTrue(
                mappings.stream()
                        .anyMatch(
                                m ->
                                        m.sourceTerm().equals("报销")
                                                && m.targetTerm().contains("差旅报销细则")));
        assertTrue(
                mappings.stream()
                        .anyMatch(
                                m ->
                                        m.sourceTerm().equalsIgnoreCase("LLM")
                                                && m.targetTerm()
                                                        .equalsIgnoreCase("Large Language Model")));

        // Verify false acronym check rejects unrelated sibling terms
        assertFalse(AutoTermAliasExtractor.isVerifiedAcronym("k3s", "Kubernetes"));
        assertTrue(AutoTermAliasExtractor.isVerifiedAcronym("k8s", "Kubernetes"));
        assertTrue(AutoTermAliasExtractor.isVerifiedAcronym("RAG", "Retrieval-Augmented Generation"));
    }

    @Test
    void bm25ScorerUsesDiscountedExpandedTermsWithoutOverridingExactHits() {
        var exactDoc = new Sag2Bm25Scorer.Candidate<>("doc-exact", "k8s", "", "k8s cluster setup", 0.1);
        var synonymDoc =
                new Sag2Bm25Scorer.Candidate<>(
                        "doc-synonym", "kubernetes", "", "kubernetes cluster setup", 0.1);
        var unrelatedDoc =
                new Sag2Bm25Scorer.Candidate<>("doc-other", "redis", "", "redis cache setup", 0.1);

        var ranked =
                Sag2Bm25Scorer.rank(
                        "k8s",
                        Map.of("kubernetes", 0.85),
                        List.of(unrelatedDoc, synonymDoc, exactDoc),
                        10,
                        Map.of("k8s", 1L, "kubernetes", 1L));

        assertEquals("doc-exact", ranked.get(0).payload());
        assertEquals("doc-synonym", ranked.get(1).payload());
        assertTrue(ranked.get(1).score() > ranked.get(2).score());
    }

    @Test
    void vocabularyExtractorScalesAcrossLargeDocumentsWithoutEarlyTruncation() {
        var chunks = new java.util.ArrayList<String>();
        for (int i = 0; i < 600; i++) {
            chunks.add("common_boilerplate unique_term_" + i + " shared_concept");
        }
        // Add a late-appearing recurring entity at the end of the document
        chunks.add("late_bridge_entity_alpha late_bridge_entity_beta");
        chunks.add("late_bridge_entity_alpha late_bridge_entity_beta");

        List<String> extracted = KbTermVocabularyExtractor.extractDocumentTerms("Large Doc", chunks);
        assertFalse(extracted.contains("common_boilerplate"));
        assertTrue(extracted.contains("late_bridge_entity_alpha"));
        assertTrue(extracted.contains("late_bridge_entity_beta"));
    }

    @Test
    void pgSearchExpandedKeywordsDiscountAndNeverDisplacePrimaryHits() {
        var mapper = mock(com.documind.kb.dao.mapper.KnowledgeChunkMapper.class);
        var props = new RagVectorProperties();
        var service = new PgKnowledgeVectorSearchService(mapper, props);

        when(mapper.hasBm25Index()).thenReturn(true);
        when(mapper.findKeywordEnabledKbId("col-1")).thenReturn("kb-1");

        var p1 = new com.documind.kb.dao.mapper.KnowledgeChunkMapper.VectorHit(
                "p1", "d1", "kb-1", "exact primary one", "Doc1", "md", 3.0);
        var p2 = new com.documind.kb.dao.mapper.KnowledgeChunkMapper.VectorHit(
                "p2", "d2", "kb-1", "exact primary two", "Doc2", "md", 2.0);
        // Expanded hit has raw BM25 score 50.0 (higher raw scale than primary 3.0), must be discounted below primaryFloor (2.0)
        var e1 = new com.documind.kb.dao.mapper.KnowledgeChunkMapper.VectorHit(
                "e1", "d3", "kb-1", "synonym expanded hit", "Doc3", "md", 50.0);

        when(mapper.searchKeywordsBm25("kb-1", "col-1", "q", 2)).thenReturn(List.of(p1, p2));
        when(mapper.searchKeywordByTermBm25(eq("kb-1"), eq("col-1"), eq("alias"), anyList(), anyInt()))
                .thenReturn(List.of(e1));

        var hits = service.searchKeywordsExpanded("col-1", "q", Map.of("alias", 0.7), 2);
        assertEquals(List.of("p1", "p2", "e1"), hits.stream().map(h -> h.chunkId()).toList());
        assertTrue(hits.get(1).score() > hits.get(2).score());
    }
}
