package com.documind.rag.prompt;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class QueryFocusTest {
    @Test void reserveSlotsForMissingNamesAndConditions() {
        var focus = new QueryFocus("North Harbor volume and South Island wait_time");
        var pool = java.util.List.of("North Harbor volume", "North Harbor volume", "South Island wait_time",
                "unrelated", "South Island");
        assertEquals(java.util.List.of(2), focus.complementary(pool, java.util.List.of(0), 1));
        assertTrue(new QueryFocus("unavailable").complementary(pool, java.util.List.of(), 2).isEmpty());
        assertTrue(QueryFocus.anchors("Find Noël Durand's team").contains("Noël Durand"));
    }

    @Test void fallbackRespectsIdentifiersAndHanBigrams() {
        var focus = new QueryFocus("什么是 worker_count 的生效时间");
        assertTrue(focus.coverage("worker_count 生效时间") > focus.coverage("worker_count"));
        assertEquals(0.0, new QueryFocus("worker_count").coverage("old_worker_count worker_counts"));
        assertEquals(1.0, new QueryFocus("worker_count").coverage("配置worker_count参数"));
    }

    @Test void repeatsPreserveNumbersOrderAndQuestionWords() {
        var earlier = new QueryFocus("Flights from Rome to Paris 3");
        assertTrue(earlier.repeats(new QueryFocus("flights from Rome   to Paris 3?")));
        assertFalse(earlier.repeats(new QueryFocus("Flights from Rome to Paris 4")));
        assertFalse(earlier.repeats(new QueryFocus("Flights from Paris to Rome 3")));
        assertFalse(new QueryFocus("who directed").repeats(new QueryFocus("when directed")));
    }
}
