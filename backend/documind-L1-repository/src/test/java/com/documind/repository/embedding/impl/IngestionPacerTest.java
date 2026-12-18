package com.documind.repository.embedding.impl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IngestionPacerTest {
    @Test void reconcilesReportedTokensAndPreservesMinimumRequestGap() {
        var pacer = new IngestionPacer(1500, 440_000);
        long start = System.nanoTime();
        assertEquals(0, pacer.reserve(start, 4400));
        assertEquals(600_000_000L, pacer.reserve(start, 1));
        pacer.reconcile(4400, 2200);
        assertEquals(300_000_000L, pacer.reserve(start, 1));
        long second = start + 300_000_000L;
        assertEquals(0, pacer.reserve(second, 1));
        assertEquals(40_000_000L, pacer.reserve(second, 1));
        pacer.reconcile(1, 8800);
        assertEquals(1_200_000_000L, pacer.reserve(second, 1));
    }

    @Test void missingUsageKeepsReservationAndIdleTimeDoesNotAccumulateCredit() {
        var pacer = new IngestionPacer(0, 60_000);
        long start = System.nanoTime() + 10_000_000_000L;
        assertEquals(0, pacer.reserve(start, 500));
        pacer.reconcile(500, 0);
        assertEquals(500_000_000L, pacer.reserve(start, 1));
        assertThrows(IllegalArgumentException.class, () -> new IngestionPacer(-1, 0));
    }
}
