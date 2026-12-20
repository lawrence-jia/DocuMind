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
                out.add("doc://" + doc.id() + "\t" + doc.name() + "\t" + doc.fileType()
                        + "\tchunks=" + doc.chunkCount()
                        + (doc.summary() == null || doc.summary().isBlank() ? "" : "\t" + doc.summary()));
                if (out.size() >= limit) return String.join("\n", out);
            }
        }
        return out.isEmpty() ? "当前知识库没有可用文档" : String.join("\n", out);
    }

    String readDocument(AgentTask task, String handle, String query, int radius, int limit) {
        if (handle == null || !handle.startsWith("doc://")) return "请使用 list_documents 返回的 doc:// 文档句柄";
        String docId = handle.substring("doc://".length()).strip();
        if (docId.isBlank()) return "文档句柄为空";
        int max = Math.max(1, Math.min(limit, 20));
        for (String kbId : task.turn.kbIds()) {
            check(task);
            boolean inScope = catalog.listDocuments(kbId, 100).stream().anyMatch(doc -> doc.id().equals(docId));
            if (!inScope) continue;
            var scope = catalog.requireReady(kbId);
            var hits = limits.database.call(() -> search.readDocumentById(scope.collectionName(), docId,
                    query == null ? "" : query.strip(), Math.max(0, Math.min(radius, 4)), task.asOf));
            check(task);
            return hits.stream().limit(max).map(hit -> hit.content()).reduce((a, b) -> a + "\n\n" + b)
                    .orElse("文档没有可用正文");
        }
        return "文档不在当前知识库范围内或已不可用";
    }

    String graphSearch(AgentTask task, String query, int limit) {
        if (query == null || query.isBlank()) return "请提供实体或关系查询";
        int max = Math.max(1, Math.min(limit, 20));
        var out = new java.util.ArrayList<String>();
        for (String kbId : task.turn.kbIds()) {
            check(task);
            var scope = catalog.requireReady(kbId);
            var hits = limits.database.call(() -> search.searchEntities(scope.collectionName(), query.strip(), max, task.asOf));
            for (var hit : hits) out.add(hit.content());
            if (out.size() >= max) break;
        }
        return out.isEmpty() ? "当前知识库没有可用的图谱实体命中" : String.join("\n\n", out.stream().limit(max).toList());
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
