package com.documind.agent;

import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceBuilder;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagEvidence.Vector;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.Context;

import java.util.*;
import java.util.function.BooleanSupplier;

import static com.documind.rag.retrieval.RagRetrievalService.identity;

/** A tool may refine a search or inspect a previously shown passage, never choose a KB or document ID. */
record AgentEvidence(RagRetrievalService retrieval, RetrievalPipeline pipeline,
                     RagChatProperties properties) {
    private static final int MAX_HITS = 16;

    String execute(AgentTask task, String name, JsonNode args) {
        task.tools.add(name);
        return switch (name) {
            case "search" -> search(task, args.path("query").asText().strip());
            case "read" -> read(task, args.path("source").asInt(), args.path("focus").asText("").strip());
            case "assess" -> assess(task, snapshot(task)).name();
            default -> throw new IllegalArgumentException("未知工具");
        };
    }

    private String search(AgentTask task, String query) {
        if (query.isBlank() || query.codePointCount(0, query.length()) > 2000) return "请提供简短检索词";
        if (task.queries.contains(query)) return "该问题已检索，请改用尚未核对的实体或条件";
        task.queries.add(query);
        int topK = Math.min(MAX_HITS, properties.getTopK());
        var targets = task.turn.kbIds().stream()
                .map(id -> new RagRetrievalService.Target(id, List.of(query), topK)).toList();
        var found = retrieval.retrieveRouted(targets, cancelled(task), properties.getFeedbackKinds(),
                null, null, task.asOf);

        // Interleave rather than replace: a follow-up question often depends on an earlier hit.
        var ranked = new LinkedHashMap<String, Vector>();
        for (var old : task.hits)
            if (task.excerpts.containsKey(identity(old))) ranked.put(identity(old), old);
        for (int i = 0; i < Math.max(found.size(), task.hits.size()); i++) {
            if (i < found.size()) ranked.putIfAbsent(identity(found.get(i)), (Vector) found.get(i));
            if (i < task.hits.size()) ranked.putIfAbsent(identity(task.hits.get(i)), task.hits.get(i));
        }
        task.hits = ranked.values().stream().limit(MAX_HITS).toList();
        return "本次检索命中 " + found.size() + " 条，合并后的证据见最新上下文";
    }

    private String read(AgentTask task, int index, String focus) {
        if (index < 1 || index > task.shown.size()) return "请使用当前上下文中存在的来源编号";
        String key = task.shown.get(index - 1);
        var item = current(task).stream().filter(e -> identity(e).equals(key)).findFirst().orElse(null);
        if (item == null) return "来源已更新，请重新检索";
        String content = item.content();
        int offset = content.indexOf(focus);
        if (offset < 0) return "原文未找到指定片段，请选择原文中的词语";
        int position = content.codePointCount(0, offset);
        int length = content.codePointCount(0, content.length());
        int begin = Math.max(0, Math.min(length - 1200, position - 400));
        String excerpt = content.substring(content.offsetByCodePoints(0, begin),
                content.offsetByCodePoints(0, Math.min(length, begin + 1200)));
        task.excerpts.put(key, excerpt);
        return "已定位原文，精读片段已加入最新证据";
    }

    private List<RagEvidence> current(AgentTask task) {
        var valid = retrieval.revalidate(task.turn.kbIds(), task.hits, task.asOf, cancelled(task));
        if (valid.size() != task.hits.size()) {
            task.hits = valid.stream().map(Vector.class::cast).toList();
            task.excerpts.keySet().retainAll(valid.stream().map(RagRetrievalService::identity).toList());
        }
        return valid;
    }

    EvidenceSnapshot preview(AgentTask task) {
        var turn = task.turn;
        var hits = retrieval.preview(turn.kbIds(), turn.question(), 4, cancelled(task), task.asOf);
        return render(task, hits, Map.of());
    }

    EvidenceSnapshot snapshot(AgentTask task) {
        if (task.hits.isEmpty()) return EvidenceSnapshot.EMPTY;
        // Keep useful leads for merging, but never allow an incomplete preview to justify a first-step answer.
        if (task.queries.isEmpty() && task.jev != null && "SUPPLEMENT".equals(task.jev.route()))
            return EvidenceSnapshot.EMPTY;
        var valid = new ArrayList<>(current(task));
        var quotes = new HashMap<RagEvidence, String>();
        for (var item : valid) {
            String excerpt = task.excerpts.get(identity(item));
            if (excerpt != null) quotes.put(item, excerpt);
        }
        valid.sort(Comparator.comparing(e -> !quotes.containsKey(e)));
        return render(task, valid, quotes);
    }

    private EvidenceSnapshot render(AgentTask task, List<RagEvidence> valid, Map<RagEvidence, String> quotes) {
        var turn = task.turn;
        // Bound only the business material. Keel budgets the complete model input.
        int attachmentBytes = turn.attachments().text().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int budget = Math.max(4096, Math.min(32_000, properties.getMaxInputBytes()) - attachmentBytes);
        return new EvidenceBuilder(properties, turn.question(), budget).build(valid, quotes);
    }

    RetrievalPipeline.Quality assess(AgentTask task, EvidenceSnapshot snapshot) {
        String key = snapshot.id();
        if (!key.equals(task.assessed)) {
            task.quality = pipeline.judgeEvidence(task.turn.question(), snapshot);
            task.assessed = key;
        }
        return task.quality;
    }

    static BooleanSupplier cancelled(AgentTask task) {
        Context rpc = Context.current();
        return () -> rpc.isCancelled() || Thread.currentThread().isInterrupted()
                || task.turn.deadline() <= System.currentTimeMillis();
    }
}
