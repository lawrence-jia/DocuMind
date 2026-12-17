package com.documind.rag.dao;

import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Component;

/** PostgreSQL nextval survives rollback. Unused IDs may be lost when an instance exits. */
@Component
@RequiredArgsConstructor
public class RagIds {
    private static final int BLOCK_SIZE = 1024;
    private final DSLContext database;
    private long next;
    private int remaining;

    public String nextId() {
        synchronized (this) {
            if (remaining > 0) return take();
        }
        // Do not hold the monitor while waiting for a connection. A racing refill can skip a block.
        long block = database.nextval(DSL.sequence(DSL.name("rag_id_blocks"), Long.class));
        synchronized (this) {
            if (remaining == 0) {
                next = block;
                remaining = BLOCK_SIZE;
            }
            return take();
        }
    }

    private String take() {
        remaining--;
        return Long.toString(next++);
    }
}
