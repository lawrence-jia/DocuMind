package com.documind.agent;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.repository.rerank.ResourceLimiter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/** Resolve scope from the turn and the cited passage, never from model-supplied storage IDs. */
record AgentSources(KnowledgeBaseCatalog catalog, KnowledgeVectorSearchService search, ResourceLimiter limits) {
    String listDocuments(AgentTask task, int limit) {
        var out = new java.util.ArrayList<String>();
        int remaining = Math.max(1, Math.min(limit, 50));
        for (String id : task.turn.kbIds()) {
            check(task);
            for (var doc : catalog.listDocuments(id, remaining)) {
                out.add(doc.id() + "\t" + doc.name() + "\t" + doc.fileType()
                        + "\tchunks=" + doc.chunkCount()
                        + (doc.summary() == null || doc.summary().isBlank() ? "" : "\t" + doc.summary()));
                if (out.size() >= limit) return String.join("\n", out);
            }
        }
        return out.isEmpty() ? "当前知识库没有可用文档" : String.join("\n", out);
    }

    Optional<List<Hit>> keyword(AgentTask task, String query, int limit) {
        var hits = new ArrayList<Hit>();
        boolean enabled = false;
        for (String id : task.turn.kbIds()) {
            check(task);
            var scope = catalog.requireReady(id);
            if (!scope.keywordEnabled()) continue;
            enabled = true;
            hits.addAll(limits.database.call(() ->
                    search.searchKeywords(scope.collectionName(), query, limit, task.asOf)));
        }
        check(task);
        if (!enabled) return Optional.empty();
        // Keep literal identifiers even when a semantic ranker would reject a bare code.
        hits.sort(Comparator.comparing((Hit h) -> !h.content().contains(query))
                .thenComparing(Hit::score, Comparator.nullsLast(Comparator.reverseOrder())));
        return Optional.of(hits.stream().limit(limit).toList());
    }

    List<Hit> read(AgentTask task, Hit anchor, String phrase, int radius) {
        check(task);
        if (!task.turn.kbIds().contains(anchor.kbId())) throw new IllegalArgumentException("来源不在当前范围内");
        var scope = catalog.requireReady(anchor.kbId());
        var hits = limits.database.call(() ->
                search.readDocument(scope.collectionName(), anchor, phrase, radius, task.asOf));
        check(task);
        return hits;
    }

    private static void check(AgentTask task) {
        if (AgentEvidence.cancelled(task).getAsBoolean()) throw new CancellationException();
    }
}
