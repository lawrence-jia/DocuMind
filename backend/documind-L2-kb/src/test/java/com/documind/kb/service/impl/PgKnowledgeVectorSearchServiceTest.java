package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.repository.vector.config.RagVectorProperties;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;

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
    void fastPathSkipsFallbackAndEnablesIterativeScanOnceInsideReadTransaction() {
        var mapper = mock(KnowledgeChunkMapper.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(mapper.supportsHnswIterativeScan()).thenReturn(true);
        var hit =
                new KnowledgeChunkMapper.VectorHit(
                        "c1", "d1", "kb1", "body", "doc.md", "md", 0.12);
        when(mapper.searchVectors(eq("col"), anyString(), eq(1))).thenReturn(List.of(hit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768(), txManager);

        assertEquals(1, service.search("col", unitVector768(), 1).size());
        assertEquals(1, service.search("col", unitVector768(), 1).size());

        verify(mapper, times(1)).supportsHnswIterativeScan();
        verify(mapper, times(2)).enableHnswIterativeScan();
        verify(mapper, never()).hasAtLeastCollectionVectors(anyString(), anyInt());
        verify(mapper, never()).searchVectorsExact(anyString(), anyString(), anyInt());
    }

    @Test
    void fallsBackToExactSearchWhenPostFilteringTruncatesDenseCollection() {
        var mapper = mock(KnowledgeChunkMapper.class);
        when(mapper.searchVectors(eq("col"), anyString(), eq(2))).thenReturn(List.of());
        when(mapper.hasAtLeastCollectionVectors("col", 80)).thenReturn(true);
        var exactHit =
                new KnowledgeChunkMapper.VectorHit(
                        "c201", "d2", "kb1", "valid chunk", "doc.md", "md", 0.25);
        when(mapper.searchVectorsExact(eq("col"), anyString(), eq(2)))
                .thenReturn(List.of(exactHit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());
        var hits = service.search("col", unitVector768(), 2);

        assertEquals(1, hits.size());
        assertEquals("c201", hits.get(0).chunkId());
        verify(mapper).searchVectorsExact(eq("col"), anyString(), eq(2));
    }

    @Test
    void stagedVectorsTriggerExactFallbackInSmallCollection() {
        var mapper = mock(KnowledgeChunkMapper.class);
        when(mapper.searchVectors(eq("col"), anyString(), eq(1))).thenReturn(List.of());
        when(mapper.hasStagedCollectionVectors("col")).thenReturn(true);
        var oldHit = new KnowledgeChunkMapper.VectorHit(
                "published", "doc", "kb", "previous source", "doc.md", "md", 0.25);
        when(mapper.searchVectorsExact(eq("col"), anyString(), eq(1))).thenReturn(List.of(oldHit));

        var service = new PgKnowledgeVectorSearchService(mapper, props768());

        assertEquals("published", service.search("col", unitVector768(), 1).get(0).chunkId());
    }

    @Test
    void smallCollectionBelowCandidateThresholdDoesNotTriggerExactScan() {
        var mapper = mock(KnowledgeChunkMapper.class);
        when(mapper.searchVectors(eq("tiny"), anyString(), eq(5))).thenReturn(List.of());
        when(mapper.hasAtLeastCollectionVectors("tiny", 80)).thenReturn(false);

        var service = new PgKnowledgeVectorSearchService(mapper, props768());
        var hits = service.search("tiny", unitVector768(), 5);

        assertTrue(hits.isEmpty());
        verify(mapper, never()).searchVectorsExact(anyString(), anyString(), anyInt());
    }
}
