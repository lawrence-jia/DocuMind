package com.documind.repository.batch;

import com.documind.foundation.exceptions.ServiceException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * Reusable bounded, deadline-aware dynamic micro-batcher shared by Embedding and JEV online callers.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>No unbounded worker queue: dispatchers acquire {@code executionPermits} before draining a batch,
 *       backed by a zero-queue {@link SynchronousQueue} executor.</li>
 *   <li>Shared absolute deadlines: timed-out or cancelled items are removed from the queue and skipped
 *       before invoking {@code executor}, while live items in the same batch proceed normally.</li>
 *   <li>3-tier load-adaptive scheduling: idle requests dispatch immediately (0ms wait); busy systems
 *       coalesce briefly ({@code minWaitMs..maxWaitMs}); heavy backlog drains full batches immediately.</li>
 * </ul>
 */
public final class DynamicMicroBatcher<K, I, O> implements AutoCloseable {

    private final BiFunction<List<I>, K, List<O>> executor;
    private final ToIntFunction<I> weightFn;
    private final Consumer<I> validator;
    private final int minBatchSize;
    private final int maxBatchSize;
    private final int maxWeight;
    private final long minWaitMs;
    private final long maxWaitMs;
    private final int maxConcurrent;
    private final int queueCapacity;
    private final String namePrefix;
    private final long timeoutNanos;
    private final Semaphore executionPermits;
    private final ExecutorService workers;
    private final ConcurrentHashMap<K, KeyQueue> queues = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();

    public DynamicMicroBatcher(
            BiFunction<List<I>, K, List<O>> executor,
            ToIntFunction<I> weightFn,
            Consumer<I> validator,
            int minBatchSize,
            int maxBatchSize,
            int maxWeight,
            long minWaitMs,
            long maxWaitMs,
            int maxConcurrent,
            int queueCapacity,
            String namePrefix,
            long timeoutSeconds) {
        this.executor = executor;
        this.weightFn = weightFn;
        this.validator = validator;
        this.maxBatchSize = Math.max(1, maxBatchSize);
        this.minBatchSize = Math.max(1, Math.min(minBatchSize, this.maxBatchSize));
        this.maxWeight = Math.max(1, maxWeight);
        this.minWaitMs = Math.max(0L, minWaitMs);
        this.maxWaitMs = Math.max(this.minWaitMs, maxWaitMs);
        this.maxConcurrent = Math.max(1, maxConcurrent);
        // Honor caller's exact queueCapacity (even when smaller than maxBatchSize for strict backpressure).
        this.queueCapacity = Math.max(1, queueCapacity);
        this.namePrefix = namePrefix == null || namePrefix.isBlank() ? "micro-batch" : namePrefix;
        this.timeoutNanos = TimeUnit.SECONDS.toNanos(Math.max(1L, timeoutSeconds));
        this.executionPermits = new Semaphore(this.maxConcurrent, true);
        AtomicInteger workerSeq = new AtomicInteger();
        this.workers =
                new ThreadPoolExecutor(
                        this.maxConcurrent,
                        this.maxConcurrent,
                        0L,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(this.maxConcurrent),
                        r -> {
                            Thread t = new Thread(r, this.namePrefix + "-worker-" + workerSeq.incrementAndGet());
                            t.setDaemon(true);
                            return t;
                        });
    }

    public int activeQueueCount() {
        return queues.size();
    }

    public O submit(K key, I item) {
        return submitBatch(key, java.util.Collections.singletonList(item)).get(0);
    }

    public List<O> submitBatch(K key, List<I> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        if (validator != null) {
            for (I item : items) {
                validator.accept(item);
            }
        }
        if (closed.get()) {
            throw new ServiceException(namePrefix + " 服务正在关闭");
        }
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        List<PendingItem> submitted = new ArrayList<>(items.size());
        try {
            for (I item : items) {
                int weight = Math.max(0, weightFn == null ? 1 : weightFn.applyAsInt(item));
                submitted.add(enqueue(key, item, weight, deadlineNanos));
            }
            List<O> results = new ArrayList<>(submitted.size());
            for (int i = 0; i < submitted.size(); i++) {
                PendingItem pending = submitted.get(i);
                results.add(await(pending, deadlineNanos, submitted, i));
            }
            return results;
        } catch (RuntimeException ex) {
            cancelAndRemove(submitted, 0);
            throw ex;
        }
    }

    private PendingItem enqueue(K key, I item, int weight, long deadlineNanos) {
        while (true) {
            KeyQueue kq = queues.computeIfAbsent(key, KeyQueue::new);
            PendingItem pending = new PendingItem(kq, item, weight, deadlineNanos, new CompletableFuture<>());
            kq.lock.lock();
            try {
                if (closed.get()) {
                    throw new ServiceException(namePrefix + " 服务正在关闭");
                }
                if (kq.retired) {
                    continue;
                }
                pruneLocked(kq, System.nanoTime());
                if (kq.items.size() >= queueCapacity) {
                    throw new ServiceException(namePrefix + " 排队已满，请稍后重试");
                }
                kq.items.add(pending);
                kq.startDispatcherIfNeeded();
                kq.notEmpty.signalAll();
                return pending;
            } finally {
                kq.lock.unlock();
            }
        }
    }

    private O await(PendingItem pending, long deadlineNanos, List<PendingItem> all, int fromIndex) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            cancelAndRemove(all, fromIndex);
            throw new ServiceException(namePrefix + " 批量等待超时");
        }
        try {
            return pending.future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelAndRemove(all, fromIndex);
            throw new ServiceException(namePrefix + " 请求已取消");
        } catch (TimeoutException e) {
            cancelAndRemove(all, fromIndex);
            throw new ServiceException(namePrefix + " 批量等待超时");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new ServiceException(namePrefix + " 批量执行失败");
        }
    }

    private void cancelAndRemove(List<PendingItem> items, int fromIndex) {
        for (int i = fromIndex; i < items.size(); i++) {
            PendingItem p = items.get(i);
            p.cancelled.set(true);
            KeyQueue kq = p.queue;
            kq.lock.lock();
            try {
                kq.items.removeIf(item -> item.cancelled.get());
            } finally {
                kq.lock.unlock();
            }
        }
    }

    private void pruneLocked(KeyQueue kq, long nowNanos) {
        if (kq.items.isEmpty()) return;
        ServiceException timeout = null;
        var it = kq.items.iterator();
        while (it.hasNext()) {
            PendingItem p = it.next();
            if (p.cancelled.get()) {
                it.remove();
            } else if (nowNanos >= p.deadlineNanos) {
                p.cancelled.set(true);
                it.remove();
                if (timeout == null) timeout = new ServiceException(namePrefix + " 批量等待超时");
                p.future.completeExceptionally(timeout);
            }
        }
    }

    public int targetBatchSize(int queued) {
        if (inFlight.get() == 0 && queued < minBatchSize) {
            return 1;
        }
        if (queued >= maxBatchSize) {
            return maxBatchSize;
        }
        double load = loadFactor(queued);
        int span = maxBatchSize - minBatchSize;
        return Math.max(1, Math.min(maxBatchSize, minBatchSize + (int) Math.round(span * load)));
    }

    public long targetWaitMs(int queued) {
        // Low load (idle) or heavy backlog: dispatch immediately without adding artificial wait.
        if (inFlight.get() == 0 && queued < minBatchSize) {
            return 0L;
        }
        if (queued >= maxBatchSize) {
            return 0L;
        }
        double load = loadFactor(queued);
        long span = maxWaitMs - minWaitMs;
        return Math.max(0L, Math.min(maxWaitMs, minWaitMs + Math.round(span * load)));
    }

    private double loadFactor(int queued) {
        double raw = (inFlight.get() + queued / (double) maxBatchSize) / maxConcurrent;
        return Math.max(0.0, Math.min(1.0, raw));
    }

    private void retireLocked(KeyQueue kq) {
        kq.dispatcherRunning = false;
        kq.retired = true;
        queues.remove(kq.key, kq);
    }

    private void dispatchLoop(KeyQueue kq) {
        try {
            while (true) {
                if (!waitUntilWorkOrIdleExit(kq)) {
                    return;
                }
                // Acquire an execution permit BEFORE draining from the bounded queue so no unbounded
                // backlog can accumulate in the worker executor.
                if (!acquirePermit(kq)) {
                    return;
                }
                List<PendingItem> batch = null;
                boolean handedOff = false;
                try {
                    batch = takeBatch(kq);
                    if (batch == null) {
                        return;
                    }
                    if (batch.isEmpty()) {
                        continue;
                    }
                    List<PendingItem> toRun = batch;
                    inFlight.incrementAndGet();
                    try {
                        workers.execute(() -> runBatch(kq.key, toRun));
                        handedOff = true;
                    } catch (RuntimeException rejected) {
                        inFlight.decrementAndGet();
                        toRun.forEach(item -> item.future.completeExceptionally(rejected));
                    }
                } finally {
                    if (!handedOff) {
                        executionPermits.release();
                    }
                }
            }
        } finally {
            kq.lock.lock();
            try {
                if (!closed.get() && !kq.items.isEmpty()) {
                    kq.dispatcherRunning = false;
                    kq.startDispatcherIfNeeded();
                } else {
                    retireLocked(kq);
                }
            } finally {
                kq.lock.unlock();
            }
        }
    }

    private boolean waitUntilWorkOrIdleExit(KeyQueue kq) {
        kq.lock.lock();
        try {
            while (true) {
                pruneLocked(kq, System.nanoTime());
                if (!kq.items.isEmpty()) {
                    return true;
                }
                if (closed.get()) {
                    retireLocked(kq);
                    return false;
                }
                kq.notEmpty.awaitNanos(TimeUnit.MILLISECONDS.toNanos(Math.max(10L, maxWaitMs)));
                pruneLocked(kq, System.nanoTime());
                if (kq.items.isEmpty()) {
                    retireLocked(kq);
                    return false;
                }
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            retireLocked(kq);
            return false;
        } finally {
            kq.lock.unlock();
        }
    }

    private boolean acquirePermit(KeyQueue kq) {
        while (!closed.get()) {
            try {
                if (executionPermits.tryAcquire(Math.max(10L, minWaitMs), TimeUnit.MILLISECONDS)) {
                    return true;
                }
                // Keep pruning expired waiters while blocked waiting for a worker permit.
                kq.lock.lock();
                try {
                    pruneLocked(kq, System.nanoTime());
                    if (kq.items.isEmpty()) {
                        retireLocked(kq);
                        return false;
                    }
                } finally {
                    kq.lock.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                kq.lock.lock();
                try {
                    retireLocked(kq);
                } finally {
                    kq.lock.unlock();
                }
                return false;
            }
        }
        kq.lock.lock();
        try {
            retireLocked(kq);
        } finally {
            kq.lock.unlock();
        }
        return false;
    }

    private List<PendingItem> takeBatch(KeyQueue kq) {
        kq.lock.lock();
        try {
            pruneLocked(kq, System.nanoTime());
            if (kq.items.isEmpty()) {
                if (closed.get()) {
                    retireLocked(kq);
                    return null;
                }
                return List.of();
            }
            long firstSeenNanos = System.nanoTime();
            while (true) {
                pruneLocked(kq, System.nanoTime());
                int queued = kq.items.size();
                if (queued == 0) {
                    return List.of();
                }
                int targetSize = targetBatchSize(queued);
                long waitMs = targetWaitMs(queued);
                long remainingNanos =
                        TimeUnit.MILLISECONDS.toNanos(waitMs) - (System.nanoTime() - firstSeenNanos);
                if (closed.get() || queued >= targetSize || remainingNanos <= 0L) {
                    break;
                }
                kq.notEmpty.awaitNanos(remainingNanos);
            }
            pruneLocked(kq, System.nanoTime());
            List<PendingItem> batch = new ArrayList<>(Math.min(maxBatchSize, kq.items.size()));
            int usedWeight = 0;
            int idx = 0;
            while (idx < kq.items.size() && batch.size() < maxBatchSize) {
                PendingItem candidate = kq.items.get(idx);
                if (!batch.isEmpty() && candidate.weight > maxWeight - usedWeight) {
                    break;
                }
                batch.add(candidate);
                usedWeight += candidate.weight;
                idx++;
            }
            kq.items.subList(0, idx).clear();
            return batch;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            retireLocked(kq);
            return null;
        } finally {
            kq.lock.unlock();
        }
    }

    private void runBatch(K key, List<PendingItem> batch) {
        try {
            long nowNanos = System.nanoTime();
            Map<I, List<PendingItem>> grouped = new LinkedHashMap<>();
            for (PendingItem item : batch) {
                if (item.cancelled.get()) {
                    continue;
                }
                if (nowNanos >= item.deadlineNanos) {
                    item.cancelled.set(true);
                    item.future.completeExceptionally(new ServiceException(namePrefix + " 批量等待超时"));
                    continue;
                }
                grouped.computeIfAbsent(item.value, k -> new ArrayList<>()).add(item);
            }
            if (grouped.isEmpty()) {
                return;
            }
            List<I> uniqueItems = new ArrayList<>(grouped.keySet());
            List<O> outputs = executor.apply(uniqueItems, key);
            if (outputs == null || outputs.size() != uniqueItems.size()) {
                throw new ServiceException(namePrefix + " 返回条数与批次不符");
            }
            int i = 0;
            for (List<PendingItem> waiters : grouped.values()) {
                O output = outputs.get(i++);
                for (PendingItem waiter : waiters) {
                    waiter.future.complete(output);
                }
            }
        } catch (Throwable failure) {
            for (PendingItem item : batch) {
                if (!item.cancelled.get()) {
                    item.future.completeExceptionally(failure);
                }
            }
        } finally {
            inFlight.decrementAndGet();
            executionPermits.release();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ServiceException closing = new ServiceException(namePrefix + " 服务正在关闭");
        for (KeyQueue kq : queues.values()) {
            kq.lock.lock();
            try {
                for (PendingItem item : kq.items) {
                    item.cancelled.set(true);
                    item.future.completeExceptionally(closing);
                }
                kq.items.clear();
                kq.notEmpty.signalAll();
            } finally {
                kq.lock.unlock();
            }
        }
        workers.shutdownNow();
    }

    private final class PendingItem {
        final KeyQueue queue;
        final I value;
        final int weight;
        final long deadlineNanos;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final CompletableFuture<O> future;

        PendingItem(KeyQueue queue, I value, int weight, long deadlineNanos, CompletableFuture<O> future) {
            this.queue = queue;
            this.value = value;
            this.weight = weight;
            this.deadlineNanos = deadlineNanos;
            this.future = future;
        }
    }

    private final class KeyQueue {
        final K key;
        final ReentrantLock lock = new ReentrantLock();
        final Condition notEmpty = lock.newCondition();
        final List<PendingItem> items = new ArrayList<>();
        boolean dispatcherRunning;
        boolean retired;

        KeyQueue(K key) {
            this.key = key;
        }

        void startDispatcherIfNeeded() {
            if (dispatcherRunning) {
                return;
            }
            dispatcherRunning = true;
            Thread t = new Thread(() -> dispatchLoop(this), namePrefix + "-dispatch-" + key);
            t.setDaemon(true);
            t.start();
        }
    }
}
