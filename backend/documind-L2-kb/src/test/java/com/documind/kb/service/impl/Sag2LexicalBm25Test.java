package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.repository.vector.config.RagVectorProperties;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class Sag2LexicalBm25Test {

    @Test
    void tokenizerPreservesCompoundIdentifiersFiltersStopwordsAndEmitsCjkNgrams() {
        List<String> tokens = Sag2LexicalTokenizer.tokenize("What is the RFC-123 v2.1 苹果种植指南？");
        assertTrue(tokens.contains("rfc-123"));
        assertTrue(tokens.contains("rfc"));
        assertTrue(tokens.contains("123"));
        assertTrue(tokens.contains("v2.1"));
        assertTrue(tokens.contains("苹果"));
        assertTrue(tokens.contains("种植"));
        assertTrue(tokens.contains("苹果种"));
        assertFalse(tokens.contains("the"));
        assertFalse(tokens.contains("is"));
        assertFalse(tokens.contains("what"));
        assertFalse(tokens.contains("苹"));

        // Stopword-only query falls back rather than returning empty.
        assertFalse(Sag2LexicalTokenizer.tokenizeQuery("the is 的").isEmpty());
    }

    @Test
    void bm25PrioritizesRareTermsAndTitleHeadingMatchesOverBodyOnly() {
        var bodyOnly =
                new Sag2Bm25Scorer.Candidate<>(
                        "body-only", "General Notes", "## Misc", "system rfc-9110 details", 0.9);
        var titleMatch =
                new Sag2Bm25Scorer.Candidate<>(
                        "title-match", "RFC-9110 Specification", "## HTTP", "protocol overview", 0.5);
        var commonTerm =
                new Sag2Bm25Scorer.Candidate<>(
                        "common-only", "System Guide", "## System", "system system system", 0.95);

        var ranked =
                Sag2Bm25Scorer.rank(
                        "system RFC-9110",
                        List.of(commonTerm, bodyOnly, titleMatch),
                        1000L,
                        Map.of("system", 900L, "rfc-9110", 2L, "rfc", 5L, "9110", 2L));

        assertEquals("title-match", ranked.get(0).payload());
        assertEquals("body-only", ranked.get(1).payload());
        assertEquals("common-only", ranked.get(2).payload());
    }

    @Test
    void pgKeywordSearchExpandsRecallWindowAndAppliesBm25fReranking() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var service = new PgKnowledgeVectorSearchService(mapper, new RagVectorProperties());

        var noisy =
                new KnowledgeChunkMapper.VectorHit(
                        "noisy",
                        "doc-1",
                        "kb-1",
                        "## 通用说明\n\n系统配置说明 系统配置说明 系统配置说明",
                        "通用手册",
                        "md",
                        0.9);
        var exact =
                new KnowledgeChunkMapper.VectorHit(
                        "exact",
                        "doc-2",
                        "kb-1",
                        "## 故障代码 E-402\n\n连接池耗尽导致超时",
                        "故障排查指南",
                        "md",
                        0.4);

        when(mapper.searchKeywords(eq("col"), eq("系统 E-402"), eq(50), any(java.time.OffsetDateTime.class))).thenReturn(List.of(noisy, exact));
        when(mapper.countEligibleKeywordChunks("col")).thenReturn(500L);
        when(mapper.countKeywordTermDocs(eq("col"), anyList()))
                .thenReturn(
                        List.of(
                                new KnowledgeChunkMapper.TermDocFreq("系统", 450L),
                                new KnowledgeChunkMapper.TermDocFreq("e-402", 1L),
                                new KnowledgeChunkMapper.TermDocFreq("402", 1L)));

        var hits = service.searchKeywords("col", "系统 E-402", 1);
        assertEquals(1, hits.size());
        assertEquals("exact", hits.get(0).chunkId());
        assertEquals("keyword", hits.get(0).sourceType());
        assertNull(hits.get(0).distance());
        assertTrue(hits.get(0).score() > 0.0);
    }
}
