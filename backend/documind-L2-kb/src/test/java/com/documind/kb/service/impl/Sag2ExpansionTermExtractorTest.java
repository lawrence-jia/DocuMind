package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.repository.vector.config.RagVectorProperties;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

class Sag2ExpansionTermExtractorTest {

    @Test
    void prefersBridgeTermsCooccurringWithQueryInSameSentenceAndCapitalizedNames() {
        var seed =
                new Sag2ExpansionTermExtractor.Seed(
                        "s1",
                        "Project Orion was founded by Dr. Helena Vance in Zurich. General office notes mention coffee.",
                        0.95);

        var terms =
                Sag2ExpansionTermExtractor.extract(
                        "Where was Project Orion founded?",
                        List.of(seed),
                        1000L,
                        Map.of(
                                "project", 200L,
                                "orion", 3L,
                                "founded", 50L,
                                "helena", 2L,
                                "vance", 2L,
                                "zurich", 4L,
                                "coffee", 4L),
                        5);

        assertFalse(terms.isEmpty());
        // Terms in the same sentence as "Project Orion" (Helena Vance / Zurich) outrank unrelated "coffee"
        List<String> names = terms.stream().map(Sag2ExpansionTermExtractor.TermScore::term).toList();
        assertTrue(names.contains("helena vance") || names.contains("zurich"));
        int bridgePos =
                names.indexOf("helena vance") >= 0
                        ? names.indexOf("helena vance")
                        : names.indexOf("zurich");
        int coffeePos = names.indexOf("coffee");
        assertTrue(coffeePos < 0 || bridgePos < coffeePos);
    }

    @Test
    void expandByTermsInterleavesPerTermResultsAndExcludesSeenChunks() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var service = new PgKnowledgeVectorSearchService(mapper, new RagVectorProperties());

        when(mapper.countEligibleKeywordChunks("col")).thenReturn(500L);
        when(mapper.countKeywordTermDocs(eq("col"), anyList()))
                .thenReturn(
                        List.of(
                                new KnowledgeChunkMapper.TermDocFreq("alpha", 5L),
                                new KnowledgeChunkMapper.TermDocFreq("beta", 5L),
                                new KnowledgeChunkMapper.TermDocFreq("gamma", 5L)));

        var hitA1 = new KnowledgeChunkMapper.VectorHit("a1", "d2", "kb", "beta detail 1", "Doc2", "md", 0.9);
        var hitA2 = new KnowledgeChunkMapper.VectorHit("a2", "d3", "kb", "beta detail 2", "Doc3", "md", 0.8);
        var hitB1 = new KnowledgeChunkMapper.VectorHit("b1", "d4", "kb", "gamma detail 1", "Doc4", "md", 0.7);
        var seenHit = new KnowledgeChunkMapper.VectorHit("seed-1", "d1", "kb", "already seen", "Doc1", "md", 1.0);

        when(mapper.searchKeywordByTerm(eq("col"), anyString(), eq("beta"), anyList(), anyInt(), any(java.time.OffsetDateTime.class)))
                .thenReturn(List.of(seenHit, hitA1, hitA2));
        when(mapper.searchKeywordByTerm(eq("col"), anyString(), eq("gamma"), anyList(), anyInt(), any(java.time.OffsetDateTime.class)))
                .thenReturn(List.of(hitB1));

        var expanded =
                service.expandByTerms(
                        "col",
                        "alpha question",
                        List.of(
                                new KnowledgeVectorSearchService.ExpansionSeed(
                                        "seed-1", "alpha links to beta and gamma", 0.9)),
                        Set.of("seed-1"),
                        2,
                        3);

        List<String> ids = expanded.stream().map(KnowledgeVectorSearchService.Hit::chunkId).toList();
        assertFalse(ids.contains("seed-1"));
        assertEquals(3, ids.size());
        // Rank interleaving ensures both terms get slot 0/1 before beta's second hit a2
        assertTrue(ids.subList(0, 2).containsAll(List.of("a1", "b1")));
        assertEquals("a2", ids.get(2));
    }
}
