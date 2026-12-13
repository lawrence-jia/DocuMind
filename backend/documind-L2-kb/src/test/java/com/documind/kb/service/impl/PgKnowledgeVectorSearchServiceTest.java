package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.service.KnowledgeVectorSearchService.ExpansionSeed;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.repository.vector.config.RagVectorProperties;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

class PgKnowledgeVectorSearchServiceTest {

    private static RagVectorProperties props768() {
        RagVectorProperties props = new RagVectorProperties();
        props.setDimension(768);
        return props;
    }

    private static float[] unitVector768() {
        float[] v = new float[768];
        v[0] = 1.0f;
        return v;
    }

    @Test
    void broadWindowSkipsFallbackAndEnablesIterativeScanOnceInsideReadTransaction() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(mapper.supportsHnswIterativeScan()).thenReturn(true);
        when(mapper.hasAtLeastCollectionVectors(eq("col"), eq(8192), any(OffsetDateTime.class))).thenReturn(true);
        var hit =
                new KnowledgeChunkMapper.VectorHit(
                        "c1", "d1", "kb1", "body", "doc.md", "md", 0.12);
        when(mapper.searchVectors(eq("col"), anyString(), eq(1), any(OffsetDateTime.class))).thenReturn(List.of(hit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768(), txManager);

        assertEquals(1, service.search("col", unitVector768(), 1).size());
        assertEquals(1, service.search("col", unitVector768(), 1).size());

        verify(mapper, times(1)).supportsHnswIterativeScan();
        verify(mapper, times(2)).enableHnswIterativeScan();
        verify(mapper, times(2)).hasAtLeastCollectionVectors(eq("col"), eq(8192), any(OffsetDateTime.class));
        verify(mapper, never()).hasAtLeastCollectionVectors(eq("col"), eq(80), any(OffsetDateTime.class));
        verify(mapper, never()).searchVectorsExactInWindow(anyString(), anyString(), anyInt(), any(OffsetDateTime.class));
        verify(mapper, never()).searchVectorsExact(anyString(), anyString(), anyInt(), any(OffsetDateTime.class));
    }

    @Test
    void selectiveWindowUsesExactCandidatesWithTheProbeTimestamp() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var hit = new KnowledgeChunkMapper.VectorHit("c1", "d1", "kb1", "body", "doc.md", "md", 0.12);
        when(mapper.searchVectorsExactInWindow(eq("col"), anyString(), eq(1), eq(asOf))).thenReturn(List.of(hit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());

        assertEquals(List.of("c1"), service.search("col", unitVector768(), 1, asOf).stream().map(Hit::chunkId).toList());
        var order = inOrder(mapper);
        order.verify(mapper).hasAtLeastCollectionVectors("col", 8192, asOf);
        order.verify(mapper).searchVectorsExactInWindow(eq("col"), anyString(), eq(1), eq(asOf));
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void fallsBackToExactSearchWhenNonIterativeAnnTruncatesBroadWindow() {
        var mapper = mock(KnowledgeChunkMapper.class);
        when(mapper.hasAtLeastCollectionVectors(eq("col"), eq(8192), any(OffsetDateTime.class))).thenReturn(true);
        when(mapper.searchVectors(eq("col"), anyString(), eq(2), any(OffsetDateTime.class))).thenReturn(List.of());
        when(mapper.hnswSearchBudget()).thenReturn(40);
        when(mapper.hasAtLeastCollectionVectors(eq("col"), eq(40), any(OffsetDateTime.class))).thenReturn(true);
        var exactHit =
                new KnowledgeChunkMapper.VectorHit(
                        "c201", "d2", "kb1", "valid chunk", "doc.md", "md", 0.25);
        when(mapper.searchVectorsExact(eq("col"), anyString(), eq(2), any(OffsetDateTime.class)))
                .thenReturn(List.of(exactHit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());
        var hits = service.search("col", unitVector768(), 2);

        assertEquals(1, hits.size());
        assertEquals("c201", hits.get(0).chunkId());
        verify(mapper).searchVectorsExact(eq("col"), anyString(), eq(2), any(OffsetDateTime.class));
    }

    @Test
    void stagedVectorsTriggerExactFallbackInSmallWindow() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        when(mapper.searchVectorsExactInWindow(eq("col"), anyString(), eq(1), eq(asOf))).thenReturn(List.of());
        when(mapper.hasStagedCollectionVectors("col")).thenReturn(true);
        var oldHit = new KnowledgeChunkMapper.VectorHit(
                "published", "doc", "kb", "previous source", "doc.md", "md", 0.25);
        when(mapper.searchVectorsExact(eq("col"), anyString(), eq(1), eq(asOf))).thenReturn(List.of(oldHit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());

        assertEquals("published", service.search("col", unitVector768(), 1, asOf).get(0).chunkId());
        verify(mapper).searchVectorsExact(eq("col"), anyString(), eq(1), eq(asOf));
        verify(mapper, never()).hnswSearchBudget();
    }

    @Test
    void bm25WidensOnceAfterFilteringAndKeepsTheSameTimestamp() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var row = new KnowledgeChunkMapper.VectorHit(
                "chunk", "doc", "kb", "body", "doc.md", "md", 0.8, null, 1, "v2", asOf, null, 2L);
        when(mapper.hasBm25Index()).thenReturn(true);
        when(mapper.findKeywordEnabledKbId("col")).thenReturn("kb");
        when(mapper.searchKeywordsBm25("kb", "col", "policy", 2, 60, asOf))
                .thenReturn(List.of(bm25(null, true)));
        when(mapper.searchKeywordsBm25("kb", "col", "policy", 2, 240, asOf))
                .thenReturn(List.of(bm25(row, false)));

        var hits = new PgKnowledgeVectorSearchService(mapper, props768()).searchKeywords("col", "policy", 2, asOf);

        assertEquals(List.of("chunk"), hits.stream().map(Hit::chunkId).toList());
        assertEquals(2L, hits.get(0).publishedParseVersion());
        var order = inOrder(mapper);
        order.verify(mapper).searchKeywordsBm25("kb", "col", "policy", 2, 60, asOf);
        order.verify(mapper).searchKeywordsBm25("kb", "col", "policy", 2, 240, asOf);
        verify(mapper, never()).searchKeywords(anyString(), anyString(), anyInt(), any(OffsetDateTime.class));
    }

    @Test
    void fullBm25WindowsWithNoEligibleHitsFallBackToScopedKeywordSearch() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var eligible = new KnowledgeChunkMapper.VectorHit(
                "eligible", "doc", "kb", "policy", "doc.md", "md", 0.8);
        when(mapper.hasBm25Index()).thenReturn(true);
        when(mapper.findKeywordEnabledKbId("col")).thenReturn("kb");
        when(mapper.searchKeywordsBm25("kb", "col", "policy", 2, 60, asOf))
                .thenReturn(List.of(bm25(null, true)));
        when(mapper.searchKeywordsBm25("kb", "col", "policy", 2, 240, asOf))
                .thenReturn(List.of(bm25(null, true)));
        when(mapper.searchKeywords("col", "policy", 2, asOf)).thenReturn(List.of(eligible));

        var hits = new PgKnowledgeVectorSearchService(mapper, props768()).searchKeywords("col", "policy", 2, asOf);

        assertEquals(List.of("eligible"), hits.stream().map(Hit::chunkId).toList());
        var order = inOrder(mapper);
        order.verify(mapper).searchKeywordsBm25("kb", "col", "policy", 2, 60, asOf);
        order.verify(mapper).searchKeywordsBm25("kb", "col", "policy", 2, 240, asOf);
        order.verify(mapper).searchKeywords("col", "policy", 2, asOf);
    }

    @Test
    void termExpansionUsesTheQualifiedFallbackWithSameTimeAndExclusions() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var eligible = new KnowledgeChunkMapper.VectorHit(
                "eligible", "doc", "kb", "tributary", "doc.md", "md", 0.8);
        var excluded = List.of("seed");
        when(mapper.countEligibleKeywordChunks("col")).thenReturn(10L);
        when(mapper.countKeywordTermDocs(eq("col"), anyList()))
                .thenReturn(List.of(new KnowledgeChunkMapper.TermDocFreq("tributary", 1L)));
        when(mapper.hasBm25Index()).thenReturn(true);
        when(mapper.findKeywordEnabledKbId("col")).thenReturn("kb");
        when(mapper.searchKeywordByTermBm25("kb", "col", "tributary", excluded, 5, 40, asOf))
                .thenReturn(List.of(bm25(null, true)));
        when(mapper.searchKeywordByTermBm25("kb", "col", "tributary", excluded, 5, 160, asOf))
                .thenReturn(List.of(bm25(null, true)));
        when(mapper.searchKeywordByTerm("col", "policy", "tributary", excluded, 5, asOf))
                .thenReturn(List.of(eligible));

        var hits = new PgKnowledgeVectorSearchService(mapper, props768()).expandByTerms("col", "policy",
                List.of(new ExpansionSeed("seed", "tributary tributary", 0.9)), Set.of("seed"), 1, 5, asOf);

        assertEquals(List.of("eligible"), hits.stream().map(Hit::chunkId).toList());
        var order = inOrder(mapper);
        order.verify(mapper).searchKeywordByTermBm25("kb", "col", "tributary", excluded, 5, 40, asOf);
        order.verify(mapper).searchKeywordByTermBm25("kb", "col", "tributary", excluded, 5, 160, asOf);
        order.verify(mapper).searchKeywordByTerm("col", "policy", "tributary", excluded, 5, asOf);
    }

    private static KnowledgeChunkMapper.Bm25Row bm25(KnowledgeChunkMapper.VectorHit hit, boolean windowFull) {
        var row = new KnowledgeChunkMapper.Bm25Row();
        row.setHit(hit);
        row.setWindowFull(windowFull);
        return row;
    }

    @Test
    void finalReadRejectsTheOldPublicationAndIncompleteContext() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var retired = new Hit("seed", "doc", "kb", "old", .1, "doc.md", "md", List.of(),
                "vector", null, List.of("seed"), List.of("seed"), 2, null, null, null, 1L);
        var current = new Hit("seed", "doc", "kb", "current", .1, "doc.md", "md", List.of(),
                "vector", null, List.of("seed"), List.of("seed"), 2, null, null, null, 2L);
        var missingNeighbor = current.withContext("seed", "current with old context",
                List.of(), List.of("seed"), List.of("seed", "neighbor"));
        when(mapper.eligibleChunks(eq("col"), anyList(), eq(asOf))).thenReturn(List.of(
                KnowledgeChunkDO.builder().id("seed").docId("doc").kbId("kb").parseVersion(2L).build()));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());

        assertEquals(List.of(current),
                service.retainCurrent("col", List.of(retired, current, missingNeighbor), asOf));
        when(mapper.publishedVersions("col", List.of("doc"), asOf))
                .thenReturn(List.of(new KnowledgeChunkMapper.PublishedVersion("doc", 2L)));
        assertTrue(service.hasPublishedVersionDrift("col", List.of(retired), asOf));
        assertFalse(service.hasPublishedVersionDrift("col", List.of(missingNeighbor), asOf));
    }

    @Test
    void unsaturatedSmallWindowReturnsAvailableHitsWithoutFullExactFallback() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var hit = new KnowledgeChunkMapper.VectorHit("c1", "d1", "kb1", "body", "doc.md", "md", 0.12);
        when(mapper.searchVectorsExactInWindow(eq("tiny"), anyString(), eq(5), any(OffsetDateTime.class)))
                .thenReturn(List.of(hit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());
        var hits = service.search("tiny", unitVector768(), 5);

        assertEquals(List.of("c1"), hits.stream().map(Hit::chunkId).toList());
        verify(mapper, never()).searchVectorsExact(anyString(), anyString(), anyInt(), any(OffsetDateTime.class));
    }

    @Test
    void saturatedExactCandidateWindowUsesFullExactFallback() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        var hit = new KnowledgeChunkMapper.VectorHit("c81", "d1", "kb1", "body", "doc.md", "md", 0.12);
        when(mapper.searchVectorsExactInWindow(eq("col"), anyString(), eq(1), eq(asOf))).thenReturn(List.of());
        when(mapper.hasAtLeastCollectionVectors("col", 80, asOf)).thenReturn(true);
        when(mapper.searchVectorsExact(eq("col"), anyString(), eq(1), eq(asOf))).thenReturn(List.of(hit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());
        assertEquals(List.of("c81"), service.search("col", unitVector768(), 1, asOf).stream().map(Hit::chunkId).toList());
    }

    @Test
    void batchSearchGroupsHitsByQueryIndexAndFallsBackOnlyForShortQueries() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var asOf = OffsetDateTime.parse("2026-12-02T10:00:00Z");
        when(mapper.hasAtLeastCollectionVectors("col", 8192, asOf)).thenReturn(true);
        var h0 = new KnowledgeChunkMapper.VectorHit("c0", "d1", "kb1", "body0", "doc.md", "md", 0.1);
        var h1 = new KnowledgeChunkMapper.VectorHit("c1", "d1", "kb1", "body1", "doc.md", "md", 0.2);
        when(mapper.searchVectorsBatch(eq("col"), anyList(), eq(1), eq(asOf)))
                .thenReturn(List.of(
                        new KnowledgeChunkMapper.IndexedVectorHit(0, h0)));
        when(mapper.hnswSearchBudget()).thenReturn(40);
        when(mapper.hasAtLeastCollectionVectors("col", 40, asOf)).thenReturn(true);
        when(mapper.searchVectorsExact(eq("col"), anyString(), eq(1), eq(asOf)))
                .thenReturn(List.of(h1));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());
        float[] v2 = unitVector768();
        v2[1] = 0.5f;
        var results = service.searchBatch("col", List.of(unitVector768(), v2), 1, asOf);

        assertEquals(2, results.size());
        assertEquals(List.of("c0"), results.get(0).stream().map(Hit::chunkId).toList());
        assertEquals(List.of("c1"), results.get(1).stream().map(Hit::chunkId).toList());
        verify(mapper, times(1)).searchVectorsBatch(eq("col"), argThat(l -> l.size() == 2), eq(1), eq(asOf));
        verify(mapper, times(1)).searchVectorsExact(eq("col"), anyString(), eq(1), eq(asOf));
    }
}
