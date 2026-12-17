package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ResourceLimiter;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ParallelRecallTest {

    @Test
    void batchesQueryEmbeddingsAndVectorSearchesAcrossMultipleQueries() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var embeddings = mock(EmbeddingService.class);
        var limits = new ResourceLimiter(6, 4, 4, 4, 8, 1500, false);
        var config = new RagChatProperties();
        var executor = Executors.newFixedThreadPool(4);
        try {
            var scope = new KnowledgeBaseCatalog.Scope("kb-1", "KB 1", "col-1", "emb-1", true, false);
            when(catalog.requireReady("kb-1")).thenReturn(scope);
            when(embeddings.embedQueries(eq(List.of("q1", "q2", "q3")), eq("emb-1")))
                    .thenReturn(List.of(List.of(1f, 0f), List.of(0f, 1f), List.of(1f, 1f)));
            var h1 = new Hit("c1", "d1", "kb-1", "text one", 0.1, "doc1", "md");
            var h2 = new Hit("c2", "d1", "kb-1", "text two", 0.2, "doc1", "md");
            var h3 = new Hit("c3", "d1", "kb-1", "text three", 0.3, "doc1", "md");
            when(search.searchBatch(eq("col-1"), argThat(list -> list.size() == 3), eq(10), any(OffsetDateTime.class)))
                    .thenReturn(List.of(List.of(h1), List.of(h2), List.of(h3)));

            var recall = new ParallelRecall(embeddings, search, limits, executor, () -> false, OffsetDateTime.now());
            var batch = recall.fetch(scope, List.of("q1", "q2", "q3"), 10, q -> java.util.Map.of());

            verify(embeddings, times(1)).embedQueries(List.of("q1", "q2", "q3"), "emb-1");
            verify(embeddings, never()).embed(anyString(), anyString());
            verify(search, times(1)).searchBatch(eq("col-1"), argThat(list -> list.size() == 3), eq(10), any(OffsetDateTime.class));
            verify(search, never()).search(anyString(), any(float[].class), anyInt(), any(OffsetDateTime.class));
            assertEquals(List.of(h1,h2,h3), batch.stream().flatMap(row -> row.dense().stream()).toList());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void bm25RunsInParallelWithoutWaitingForEmbedding() throws Exception {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var embeddings = mock(EmbeddingService.class);
        var limits = new ResourceLimiter(6, 4, 4, 4, 8, 1500, false);
        var config = new RagChatProperties();
        var executor = Executors.newFixedThreadPool(4);
        try {
            var scope = new KnowledgeBaseCatalog.Scope("kb-1", "KB 1", "col-1", "emb-1", true, true);
            when(catalog.requireReady("kb-1")).thenReturn(scope);

            var bm25Done = new java.util.concurrent.CountDownLatch(1);
            when(search.searchKeywords(eq("col-1"), eq("q1"), eq(10), any(OffsetDateTime.class)))
                    .thenAnswer(inv -> {
                        bm25Done.countDown();
                        return List.of(new Hit("k1", "d1", "kb-1", "bm25 hit", 0.0, "doc1", "md"));
                    });
            when(embeddings.embed(eq("q1"), eq("emb-1")))
                    .thenAnswer(inv -> {
                        // Embedding only proceeds AFTER BM25 has already executed!
                        assertTrue(bm25Done.await(3, java.util.concurrent.TimeUnit.SECONDS),
                                "BM25 must run in parallel while Embedding is in progress");
                        return List.of(1f, 0f);
                    });
            when(search.search(eq("col-1"), any(float[].class), eq(10), any(OffsetDateTime.class)))
                    .thenReturn(List.of(new Hit("v1", "d1", "kb-1", "vec hit", 0.1, "doc1", "md")));

            var recall = new ParallelRecall(embeddings, search, limits, executor, () -> false, OffsetDateTime.now());
            var batch = recall.fetch(scope, List.of("q1"), 10, q -> java.util.Map.of());

            assertEquals(1, batch.get(0).dense().size());
            assertEquals(1, batch.get(0).keyword().size());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void preservesVectorDistanceWhenBm25AndVectorMatchSameChunk() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var embeddings = mock(EmbeddingService.class);
        var limits = new ResourceLimiter(6, 4, 4, 4, 8, 1500, false);
        var config = new RagChatProperties();
        var executor = Executors.newFixedThreadPool(4);
        try {
            var scope = new KnowledgeBaseCatalog.Scope("kb-1", "KB 1", "col-1", "emb-1", true, true);
            when(catalog.requireReady("kb-1")).thenReturn(scope);
            when(embeddings.embed(eq("q1"), eq("emb-1"))).thenReturn(List.of(1f, 0f));

            var bm25Hit = new Hit("c1", "d1", "kb-1", "shared chunk", null, "doc1", "md",
                    List.of(), "keyword", 12.3, List.of("c1"), List.of("c1"));
            var vectorHit = new Hit("c1", "d1", "kb-1", "shared chunk", 0.1, "doc1", "md");
            when(search.searchKeywords(eq("col-1"), eq("q1"), eq(10), any(OffsetDateTime.class)))
                    .thenReturn(List.of(bm25Hit));
            when(search.search(eq("col-1"), any(float[].class), eq(10), any(OffsetDateTime.class)))
                    .thenReturn(List.of(vectorHit));

            var recall = new ParallelRecall(embeddings, search, limits, executor, () -> false, OffsetDateTime.now());
            var batch = recall.fetch(scope, List.of("q1"), 10, q -> java.util.Map.of());

            assertEquals(1, batch.get(0).keyword().size());
            assertEquals(0.1, batch.get(0).dense().get(0).distance());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void preservesOrderAndSharesEmbeddingsAcrossScopes() {
        var catalog = mock(KnowledgeBaseCatalog.class);
        var search = mock(KnowledgeVectorSearchService.class);
        var embeddings = mock(EmbeddingService.class);
        var queries = List.of("q1", "q2");
        var scopes = List.of("A", "B");
        when(embeddings.embedQueries(queries, "model")).thenReturn(List.of(List.of(1f), List.of(2f)));
        for (var kb : scopes) {
            when(catalog.requireReady(kb)).thenReturn(new KnowledgeBaseCatalog.Scope(kb, kb, kb, "model", true, true));
            var vectors = queries.stream().map(q -> List.of(
                    new Hit(kb + q + "V", "doc", kb, "vector", 0.1, "doc", "md"))).toList();
            when(search.searchBatch(eq(kb), anyList(), eq(10), any())).thenReturn(vectors);
            for (var q : queries) {
                String id = kb + q + "L";
                when(search.searchKeywords(eq(kb), eq(q), eq(10), any())).thenReturn(List.of(
                        new Hit(id, "doc", kb, "lexical", null, "doc", "md",
                                List.of(), "keyword", 1.0, List.of(id), List.of(id))));
            }
        }
        var recall = new ParallelRecall(embeddings, search, new ResourceLimiter(6,4,4,4,8,1500,false),
                Runnable::run, () -> false, OffsetDateTime.now());
        var order = new java.util.ArrayList<String>();
        for (var kb : scopes) {
            var batch = recall.fetch(catalog.requireReady(kb), queries, 10, q -> java.util.Map.of());
            for (var row : batch) {
                order.add(row.dense().get(0).chunkId());
                order.add(row.keyword().get(0).chunkId());
            }
        }
        assertEquals(List.of("Aq1V", "Aq1L", "Aq2V", "Aq2L", "Bq1V", "Bq1L", "Bq2V", "Bq2L"), order);
        verify(embeddings, times(1)).embedQueries(queries, "model");
    }
}
