package com.documind.repository.embedding.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.exceptions.ServiceException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DynamicEmbeddingBatcherTest {

    @Test
    void batchesConcurrentRequestsAcrossUsers() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<Integer> batchSizes = new CopyOnWriteArrayList<>();
        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> {
                    calls.incrementAndGet();
                    batchSizes.add(texts.size());
                    return texts.stream().map(t -> List.of((float) t.length(), 1.0f)).toList();
                },
                4, 16, 4096, 20, 40, 2, 128)) {
            int n = 20;
            var pool = Executors.newFixedThreadPool(n);
            try {
                var ready = new CountDownLatch(n);
                var go = new CountDownLatch(1);
                List<Future<List<Float>>> futures = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    String q = "query-" + i;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return batcher.submit(q, "m1");
                    }));
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                for (int i = 0; i < n; i++) {
                    assertEquals(List.of((float) ("query-" + i).length(), 1.0f),
                            futures.get(i).get(5, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }
        }
        assertTrue(calls.get() <= 4, "expected coalesced batches, got calls=" + calls.get() + " sizes=" + batchSizes);
    }

    @Test
    void deduplicatesIdenticalTextsWithinBatch() {
        AtomicInteger uniqueCount = new AtomicInteger();
        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> {
                    uniqueCount.addAndGet(texts.size());
                    return texts.stream().map(t -> List.of(t.length() * 2.0f)).toList();
                },
                4, 16, 4096, 15, 30, 2, 64)) {
            var res = batcher.submitBatch(List.of("dup", "dup", "other", "dup"), "m1");
            assertEquals(4, res.size());
            assertEquals(List.of(6.0f), res.get(0));
            assertEquals(List.of(6.0f), res.get(1));
            assertEquals(List.of(10.0f), res.get(2));
            assertEquals(List.of(6.0f), res.get(3));
            assertEquals(2, uniqueCount.get());
        }
    }

    @Test
    void validatesTextAndPropagatesExecutionErrors() {
        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> {
                    throw new ServiceException("boom");
                },
                2, 8, 10, 5, 10, 1, 16)) {
            assertThrows(ClientException.class, () -> batcher.submit("   ", "m1"));
            assertThrows(ClientException.class, () -> batcher.submit("01234567890", "m1"));
            ServiceException ex = assertThrows(ServiceException.class, () -> batcher.submit("ok", "m1"));
            assertEquals("boom", ex.getMessage());
        }
    }

    @Test
    void scalesBatchSizeAndWaitWindowWithLoad() {
        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> List.of(),
                4, 16, 4096, 2, 5, 2, 64)) {
            // Low load (idle) dispatches immediately with 0ms wait.
            assertEquals(1, batcher.targetBatchSize(0));
            assertEquals(0L, batcher.targetWaitMs(0));
            // Heavy backlog drains maxBatchSize immediately with 0ms wait.
            assertEquals(16, batcher.targetBatchSize(32));
            assertEquals(0L, batcher.targetWaitMs(32));
        }
    }

    @Test
    void enforcesStrictQueueBoundAndSkipsTimedOutRequests() throws Exception {
        var gate = new CountDownLatch(1);
        var enteredFirst = new CountDownLatch(1);
        var executed = new AtomicInteger();
        var rejected = new AtomicInteger();
        var timedOut = new AtomicInteger();

        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> {
                    int n = executed.addAndGet(texts.size());
                    if (n == 1) {
                        enteredFirst.countDown();
                        try {
                            gate.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return texts.stream().map(t -> List.of(1.0f)).toList();
                },
                1, 1, 4096, 2, 5, 1, 1, 1L)) {
            var pool = Executors.newFixedThreadPool(12);
            try {
                List<Future<?>> futures = new ArrayList<>();
                futures.add(pool.submit(() -> {
                    try {
                        batcher.submit("first", "m1");
                    } catch (ServiceException ex) {
                        if (!ex.getMessage().contains("超时")) throw ex;
                    }
                }));
                assertTrue(enteredFirst.await(5, TimeUnit.SECONDS));
                for (int i = 1; i < 12; i++) {
                    String q = "q-" + i;
                    futures.add(pool.submit(() -> {
                        try {
                            batcher.submit(q, "m1");
                        } catch (ServiceException ex) {
                            if (ex.getMessage().contains("排队已满")) rejected.incrementAndGet();
                            else if (ex.getMessage().contains("超时")) timedOut.incrementAndGet();
                            else throw ex;
                        }
                    }));
                }
                // Wait long enough for any queued item to time out before releasing the gate.
                Thread.sleep(1300L);
                gate.countDown();
                for (Future<?> f : futures) {
                    f.get(5, TimeUnit.SECONDS);
                }
                // After downstream recovers, a fresh request MUST still be dispatched and succeed!
                assertEquals(List.of(1.0f), batcher.submit("after-recovery", "m1"));
            } finally {
                pool.shutdownNow();
            }
        }
        assertTrue(rejected.get() >= 9, "expected most excess requests rejected immediately, got rejected=" + rejected.get());
        assertEquals(2, executed.get(), "only first + post-recovery requests should execute (timed-out requests skipped)");
        assertTrue(timedOut.get() <= 1, "expected at most 1 queued item to time out, got=" + timedOut.get());
    }

    @Test
    void handlesTenThousandRapidHandoffsWithoutUnexpectedRejection() {
        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> texts.stream().map(t -> List.of(1.0f)).toList(),
                1, 1, 4096, 0, 1, 2, 64, 5L)) {
            for (int i = 0; i < 10_000; i++) {
                assertEquals(List.of(1.0f), batcher.submit("fast-" + i, "m1"));
            }
        }
    }

    @Test
    void evictsIdleUserQueuesAfterCompletion() throws Exception {
        try (var batcher = new DynamicEmbeddingBatcher(
                (texts, modelId) -> texts.stream().map(t -> List.of(1.0f)).toList(),
                2, 4, 4096, 2, 5, 2, 16, 5L)) {
            for (int i = 0; i < 20; i++) {
                assertEquals(List.of(1.0f), batcher.submit("user:" + i, "q-" + i, "m1"));
            }
            long deadline = System.currentTimeMillis() + 2000L;
            while (batcher.activeQueueCount() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertEquals(0, batcher.activeQueueCount(), "idle per-user queues should be evicted");
        }
    }
}
