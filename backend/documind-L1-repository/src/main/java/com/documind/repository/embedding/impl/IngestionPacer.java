package com.documind.repository.embedding.impl;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 单实例平滑限速。请求前预留，收到用量后修正后续批次的发送时间。 */
final class IngestionPacer {
    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1);
    private final int tpm;
    private final long requestGap;
    private long next;

    IngestionPacer(int rpm, int tpm) {
        if (rpm < 0 || tpm < 0) throw new IllegalArgumentException("Embedding 入库速率不能为负");
        this.tpm = tpm;
        requestGap = rpm == 0 ? 0 : MINUTE / rpm;
        next = System.nanoTime();
    }

    int acquire(List<String> texts) throws InterruptedException {
        int estimate = 0;
        if (tpm > 0) {
            for (String text : texts) estimate += 2 + (text.getBytes(StandardCharsets.UTF_8).length + 3) / 4;
        }
        synchronized (this) {
            long wait;
            while ((wait = reserve(System.nanoTime(), estimate)) > 0) {
                TimeUnit.NANOSECONDS.timedWait(this, wait);
            }
        }
        return estimate;
    }

    synchronized long reserve(long now, int estimate) {
        if (next - now > 0) return next - now;
        next = now + gap(estimate);
        return 0;
    }

    synchronized void reconcile(int estimate, int actual) {
        if (actual <= 0 || tpm == 0) return;
        long adjustment = gap(actual) - gap(estimate);
        next += adjustment;
        if (adjustment < 0) notifyAll();
    }

    private long gap(int tokens) {
        return tpm == 0 ? requestGap : Math.max(requestGap, (long) Math.ceil((double) MINUTE * tokens / tpm));
    }
}
