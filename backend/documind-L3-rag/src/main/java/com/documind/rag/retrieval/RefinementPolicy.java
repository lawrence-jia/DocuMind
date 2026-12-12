package com.documind.rag.retrieval;

import com.documind.repository.rerank.ResourceLimiter;

record RefinementPolicy(int level, int queries, int steps) {
    static RefinementPolicy snapshot(ResourceLimiter limits, int next) {
        double load = Math.max(limits.database.pressure(), limits.jev.pressure());
        load = Math.max(load, limits.embedding.pressure());
        if (next > 1) load = Math.max(load, limits.chat.pressure());
        if (load >= .85) return new RefinementPolicy(1, 0, 0);
        if (load >= .6) return new RefinementPolicy(2, 2, 0);
        return new RefinementPolicy(3, 3, 5);
    }
}
