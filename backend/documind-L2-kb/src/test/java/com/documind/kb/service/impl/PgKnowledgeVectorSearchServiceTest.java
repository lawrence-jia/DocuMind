package com.documind.kb.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.repository.vector.config.RagVectorProperties;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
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
    @SuppressWarnings("unchecked")
    void fastPathSkipsFallbackAndEnablesIterativeScanOnceInsideReadTransaction() {
        var jdbc = mock(JdbcTemplate.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(jdbc.queryForObject(contains("pg_settings"), eq(Boolean.class))).thenReturn(true);
        when(jdbc.queryForObject(contains("set_config"), eq(String.class)))
                .thenReturn("relaxed_order");
        var hit = new Hit("c1", "d1", "kb1", "body", 0.12, "doc.md", "md");
        when(jdbc.query(
                        contains("WITH ann AS"),
                        any(RowMapper.class),
                        anyString(),
                        eq("col"),
                        anyString(),
                        eq(1),
                        eq(1)))
                .thenReturn(List.of(hit));

        var service = new PgKnowledgeVectorSearchService(jdbc, props768(), txManager);

        assertEquals(1, service.search("col", unitVector768(), 1).size());
        assertEquals(1, service.search("col", unitVector768(), 1).size());

        verify(jdbc, times(1)).queryForObject(contains("pg_settings"), eq(Boolean.class));
        verify(jdbc, times(2)).queryForObject(contains("set_config"), eq(String.class));
        verify(jdbc, never()).queryForObject(contains("sampled"), eq(Boolean.class), any(), any(), any());
        verify(jdbc, never())
                .query(
                        contains("WITH eligible AS MATERIALIZED"),
                        any(RowMapper.class),
                        any(),
                        any(),
                        any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToExactSearchWhenPostFilteringTruncatesDenseCollection() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(
                        contains("WITH ann AS"),
                        any(RowMapper.class),
                        anyString(),
                        eq("col"),
                        anyString(),
                        eq(2),
                        eq(2)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(contains("sampled"), eq(Boolean.class), eq(80), eq("col"), eq(80)))
                .thenReturn(true);
        var exactHit = new Hit("c201", "d2", "kb1", "valid chunk", 0.25, "doc.md", "md");
        when(jdbc.query(
                        contains("WITH eligible AS MATERIALIZED"),
                        any(RowMapper.class),
                        eq("col"),
                        anyString(),
                        eq(2)))
                .thenReturn(List.of(exactHit));

        var service = new PgKnowledgeVectorSearchService(jdbc, props768());
        var hits = service.search("col", unitVector768(), 2);

        assertEquals(1, hits.size());
        assertEquals("c201", hits.get(0).chunkId());
        verify(jdbc)
                .query(
                        contains("WITH eligible AS MATERIALIZED"),
                        any(RowMapper.class),
                        eq("col"),
                        anyString(),
                        eq(2));
    }
}
