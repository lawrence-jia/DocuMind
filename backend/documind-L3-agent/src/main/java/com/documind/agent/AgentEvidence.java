package com.documind.agent;

import cn.hutool.crypto.digest.DigestUtil;
import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceBuilder;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagEvidence.Vector;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RagRetrievalService.Selection;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.Context;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static com.documind.rag.retrieval.RagRetrievalService.identity;

/** Tools may refine a question or inspect a shown passage, never choose the scope or supply a document ID. */
record AgentEvidence(RagRetrievalService retrieval, RetrievalPipeline pipeline,
                     RagPromptBuilder prompts, RagChatProperties properties, AgentSources sources) {
    private static final Pattern QUOTED = Pattern.compile("[\"“]([^\"”]{2,80})[\"”]");
    private static final Pattern IDENTIFIER = Pattern.compile("\\b(?:[A-Z][A-Za-z0-9_-]{2,}|[A-Za-z]*\\d[A-Za-z0-9_-]*)\\b");

    String execute(AgentTask task, String name, JsonNode args) {
        task.tools.add(name);
        return switch (name) {
            case "search" -> search(task, args.path("query").asText().strip(), args.path("mode").asText("hybrid"),
                    args.path("limit").asInt(properties.getTopK()));
            case "search_batch" -> searchBatch(task, args);
            case "list_documents" -> sources.listDocuments(task, args.path("limit").asInt(30));
            case "read_document" -> sources.readDocument(task, args.path("id").asText(""),
                    args.path("query").asText(""), args.path("context").asInt(2), args.path("limit").asInt(10));
            case "query_knowledge_graph" -> sources.graphSearch(task, args.path("query").asText(""),
                    args.path("limit").asInt(10));
            case "read" -> read(task, args.path("source").asInt(), args.path("focus").asText("").strip(),
                    args.path("context").asInt());
            case "read_batch" -> readBatch(task, args);
            case "assess" -> assess(task, snapshot(task)).name();
            default -> throw new IllegalArgumentException("未知工具");
        };
    }

    private String searchBatch(AgentTask task, JsonNode args) {
        JsonNode values = args.path("queries");
        var queries = values.isTextual()
                ? Arrays.stream(values.asText().split("\\R"))
                .map(String::strip).filter(q -> !q.isBlank()).limit(5).toList()
                : values.isArray() ? java.util.stream.StreamSupport.stream(values.spliterator(), false)
                .map(JsonNode::asText).map(String::strip).filter(q -> !q.isBlank()).limit(5).toList()
                : List.<String>of();
        if (queries.isEmpty() || queries.size() > 4) return "queries 必须包含 1 至 4 个检索问题";
        String mode = args.path("mode").asText("hybrid");
        int limit = args.path("limit").asInt(properties.getTopK());
        var summaries = new ArrayList<String>();
        for (String query : queries) {
            summaries.add(query + " -> " + search(task, query, mode, limit));
        }
        return summaries.isEmpty() ? "没有有效检索问题" : "批量检索完成\n" + String.join("\n", summaries);
    }

    private String search(AgentTask task, String query, String mode, int requestedLimit) {
        int limit = Math.max(properties.getTopK(), Math.min(requestedLimit, 50));
        task.selectionLimit = Math.max(task.selectionLimit, limit);
        if (query.isBlank() || query.codePointCount(0, query.length()) > 2000) return "请提供简短检索词";
        if ("keyword".equals(mode)) {
            if (query.lines().count() != 1 || query.length() > 256) return "keyword 仅接受一条简短原文术语";
            String key = query.toLowerCase(Locale.ROOT);
            if (task.keywords.contains(key)) return "关键词已查，请改用其他线索";
            task.keywordTried = true;
            var hits = sources.keyword(task, query, limit);
            if (hits.isEmpty()) return "当前库未启用关键词索引。" + search(task, query, "hybrid", limit);
            task.keywords.add(key);
            if (hits.get().isEmpty()) return "keyword 未命中。换用原文术语或用 hybrid 提出完整问题。";
            return merge(task, hits.get(), "keyword");
        }
        if ("semantic".equals(mode)) mode = "hybrid";
        if (!"hybrid".equals(mode)) return "mode 仅支持 hybrid、semantic 或 keyword";
        String normalized = query.strip();
        if (task.queries.stream().anyMatch(normalized::equalsIgnoreCase))
            return "已经检索过，请改用尚未核对的实体或条件";
        return lookup(task, List.of(normalized), limit);
    }

    String lookup(AgentTask task, List<String> queries) {
        return lookup(task, queries, properties.getTopK());
    }

    String lookup(AgentTask task, List<String> queries, int limit) {
        task.searchRounds++;
        var turn = task.turn;
        var round = limit == properties.getTopK()
                ? pipeline.lookup(turn.kbIds(), queries, task.asOf, builder(task), task.selection,
                task.excerpts, cancelled(task))
                : pipeline.lookup(turn.kbIds(), queries, task.asOf, builder(task), task.selection,
                task.excerpts, cancelled(task), limit);
        if (round == null || round.isEmpty()) return "补查暂不可用，请根据已核实的证据作答";
        var previous = task.selection;
        var result = round.get();
        apply(task, queries, result);
        if (result.snapshot().passages().isEmpty())
            return "hybrid 没有可见结果。请改查关键实体或原文标识符。";
        return feedback("hybrid", previous, result.snapshot());
    }

    /**
     * Build the first complete evidence snapshot before Jev chooses the loop path.
     * The old four-hit preview was too small to decide whether a question was answerable.
     * A failed full lookup falls back to the cheap preview so the normal ReAct loop can
     * still recover with its search tool.
     */
    EvidenceSnapshot initial(AgentTask task) {
        if (!task.selection.hits().isEmpty()) return snapshot(task);
        var queries = initialQueries(task.turn.question());
        if (queries.isEmpty()) return EvidenceSnapshot.EMPTY;
        var round = pipeline.lookup(task.turn.kbIds(), queries, task.asOf, builder(task), task.selection,
                task.excerpts, cancelled(task));
        if (round == null || round.isEmpty()) {
            var preview = preview(task);
            if (!preview.passages().isEmpty()) {
                var vectors = preview.passages().stream().map(item -> (Vector) item.source()).toList();
                task.selection = Selection.unranked(vectors);
                task.assessed = null;
                task.quality = null;
            }
            return preview;
        }
        task.searchRounds++;
        apply(task, queries, round.get());
        return snapshot(task);
    }

    /** Deterministic WeKnora-style preflight before Keel chooses its first model action. */
    void preflight(AgentTask task) {
        var current = present(task);
        if (task.quality == RetrievalPipeline.Quality.SUFFICIENT) return;
        for (String candidate : keywordCandidates(task.turn.question())) {
            var hits = sources.keyword(task, candidate, task.selectionLimit);
            if (hits.isPresent() && !hits.get().isEmpty()) merge(task, hits.get(), "keyword-preflight");
        }
        if (!task.shown.isEmpty() && task.quality == RetrievalPipeline.Quality.PARTIAL)
            fallback(task);
        present(task);
    }

    private void apply(AgentTask task, List<String> queries, RetrievalPipeline.Round result) {
        task.queries.addAll(queries);
        var previous = task.selection;
        var merged = new LinkedHashMap<String, Vector>();
        result.selection().hits().forEach(hit -> merged.put(identity(hit), hit));
        previous.hits().forEach(hit -> merged.putIfAbsent(identity(hit), hit));
        task.selection = new Selection(merged.values().stream().limit(task.selectionLimit).toList(),
                result.selection().scores(), result.selection().bridges());
        task.assessed = result.snapshot().id();
        task.quality = result.quality();
        if (result.snapshot().passages().isEmpty()) {
            task.noProgressRounds++;
            return;
        }
        if (result.selection().hits().stream().map(RagRetrievalService::identity).toList()
                .equals(previous.hits().stream().map(RagRetrievalService::identity).toList()))
            task.noProgressRounds++;
        else
            task.noProgressRounds = 0;
    }

    private static String feedback(String mode, Selection previous, EvidenceSnapshot snapshot) {
        var old = previous.hits().stream().map(RagRetrievalService::identity).toList();
        long added = snapshot.passages().stream().filter(p -> !old.contains(identity(p.source()))).count();
        return mode + " 新增 " + added + " 条，当前可见 " + snapshot.passages().size()
                + " 条。以最新 contexts 编号为准。" + (added == 0 ? "请换检索方式或停止重复查找。" : "");
    }

    /** One bounded selection for every tool. Keep earlier bridge facts and explicit reads across lookups. */
    private String merge(AgentTask task, List<Hit> hits, String mode) {
        var previous = task.selection;
        var selected = new LinkedHashMap<String, Vector>();
        var bridges = new LinkedHashSet<>(previous.bridges());
        var scores = new LinkedHashMap<>(previous.scores());
        var first = new Vector(hits.get(0));
        selected.put(identity(first), first);
        previous.hits().stream().filter(v -> task.excerpts.containsKey(identity(v)) || bridges.contains(identity(v)))
                .forEach(v -> selected.putIfAbsent(identity(v), v));
        var old = previous.hits().iterator();
        var fresh = hits.stream().skip(1).map(Vector::new).iterator();
        while (selected.size() < task.selectionLimit && (old.hasNext() || fresh.hasNext())) {
            if (old.hasNext()) add(selected, old.next());
            if (fresh.hasNext()) add(selected, fresh.next());
        }
        var keep = selected.values().stream().limit(task.selectionLimit).toList();
        var keys = keep.stream().map(RagRetrievalService::identity).toList();
        bridges.add(identity(first));
        bridges.retainAll(keys);
        scores.keySet().retainAll(keys);
        for (String key : keys) scores.putIfAbsent(key, 0d);
        task.selection = new Selection(keep, scores, List.copyOf(bridges));
        task.noProgressRounds = keep.stream().map(RagRetrievalService::identity)
                .toList().equals(previous.hits().stream().map(RagRetrievalService::identity).toList())
                ? task.noProgressRounds + 1 : 0;
        return feedback(mode, previous, snapshot(task));
    }

    private static void add(Map<String, Vector> selected, Vector hit) {
        selected.putIfAbsent(identity(hit), hit);
    }

    private String readBatch(AgentTask task, JsonNode args) {
        JsonNode values = args.path("sources");
        var indexes = values.isTextual()
                ? Arrays.stream(values.asText().split(","))
                .map(String::strip).filter(s -> !s.isBlank()).limit(7).toList()
                : values.isArray() ? java.util.stream.StreamSupport.stream(values.spliterator(), false)
                .map(JsonNode::asText).map(String::strip).filter(s -> !s.isBlank()).limit(7).toList()
                : List.<String>of();
        if (indexes.isEmpty() || indexes.size() > 6) return "sources 必须包含 1 至 6 个当前来源编号";
        String focus = args.path("focus").asText("").strip();
        int radius = args.path("context").asInt();
        if (radius < 0 || radius > 4 || focus.length() > 256) return "context 取 0 至 4，focus 限 256 字符";
        var keys = new ArrayList<String>();
        var initial = snapshot(task);
        for (String value : indexes) {
            int index;
            try { index = Integer.parseInt(value); }
            catch (NumberFormatException invalid) { return "sources 只能包含整数编号"; }
            if (index < 1 || index > initial.passages().size()) return "请使用当前上下文中存在的来源编号";
            keys.add(identity(initial.passages().get(index - 1).source()));
        }
        var summaries = new ArrayList<String>();
        for (String key : keys) summaries.add(readKey(task, key, focus, radius));
        return "批量精读完成\n" + String.join("\n", summaries);
    }

    private String read(AgentTask task, int index, String focus, int radius) {
        if (radius < 0 || radius > 4 || focus.length() > 256) return "context 取 0 至 4，focus 限 256 字符";
        if (index < 1 || index > task.shown.size()) return "请使用当前上下文中存在的来源编号";
        String key = task.shown.get(index - 1);
        return readKey(task, key, focus, radius);
    }

    private String readKey(AgentTask task, String key, String focus, int radius) {
        var passage = snapshot(task).passages().stream().filter(p -> identity(p.source()).equals(key)).findFirst().orElse(null);
        if (passage == null) return "来源已更新，请重新检索";
        String content = passage.source().content();
        int offset = content.indexOf(focus);
        if (offset < 0 || radius > 0) {
            var anchor = ((Vector) passage.source()).hit();
            var hits = sources.read(task, anchor, offset < 0 ? focus : "", radius);
            if (hits.isEmpty()) return "该文档未找到更多匹配原文。请换用文中短语。";
            return merge(task, hits, "read");
        }
        if (content.equals(passage.citation().snippet())) return "当前来源已展示全文";
        int position = content.codePointCount(0, offset);
        int length = content.codePointCount(0, content.length());
        int begin = Math.max(0, Math.min(length - 1200, position - 400));
        String excerpt = content.substring(content.offsetByCodePoints(0, begin),
                content.offsetByCodePoints(0, Math.min(length, begin + 1200)));
        task.excerpts.put(key, excerpt);
        return "已定位原文，精读片段已加入最新证据";
    }

    private List<RagEvidence> current(AgentTask task) {
        var selected = task.selection;
        var valid = retrieval.revalidate(task.turn.kbIds(), selected.hits(), task.asOf, cancelled(task));
        if (valid.size() != selected.hits().size()) {
            task.selection = new Selection(valid.stream().map(Vector.class::cast).toList(),
                    selected.scores(), selected.bridges());
            task.excerpts.keySet().retainAll(valid.stream().map(RagRetrievalService::identity).toList());
        }
        return valid;
    }

    private EvidenceBuilder builder(AgentTask task) {
        return prompts.evidenceBuilder(task.turn.question(), task.turn.attachments().text());
    }

    EvidenceSnapshot preview(AgentTask task) {
        var turn = task.turn;
        var hits = retrieval.preview(turn.kbIds(), turn.question(), 4, cancelled(task), task.asOf);
        return builder(task).build(hits, Map.of());
    }

    /** Keep one natural-language query. The model can refine it through the normal ReAct search tool. */
    List<String> initialQueries(String question) {
        String query = question == null ? "" : question.strip();
        return query.isBlank() ? List.of() : List.of(query);
    }

    /** Try cheap deterministic fallbacks before asking the model to invent another tool call. */
    boolean fallback(AgentTask task) {
        String seed = task.queries.isEmpty() ? task.turn.question()
                : task.queries.get(task.queries.size() - 1);
        if (!task.keywordTried) {
            for (String candidate : keywordCandidates(seed)) {
                var hits = sources.keyword(task, candidate, properties.getTopK());
                if (hits != null && hits.isPresent() && !hits.get().isEmpty()) {
                    task.keywordTried = true;
                    task.keywords.add(candidate.toLowerCase(Locale.ROOT));
                    merge(task, hits.get(), "keyword-fallback");
                    return true;
                }
            }
            task.keywordTried = true;
        }
        if (!task.readTried && !task.shown.isEmpty()) {
            var anchor = snapshot(task).passages().stream().findFirst()
                    .map(p -> ((Vector) p.source()).hit()).orElse(null);
            if (anchor != null) {
                task.readTried = true;
                var hits = sources.read(task, anchor, "", 1);
                if (hits != null && !hits.isEmpty()) {
                    merge(task, hits, "read-fallback");
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> keywordCandidates(String text) {
        var result = new LinkedHashSet<String>();
        var matcher = QUOTED.matcher(text);
        while (matcher.find() && result.size() < 3) result.add(matcher.group(1).strip());
        matcher = IDENTIFIER.matcher(text);
        while (matcher.find() && result.size() < 3) result.add(matcher.group());
        return result.stream().filter(item -> item.length() >= 2 && item.length() <= 256).toList();
    }

    EvidenceSnapshot snapshot(AgentTask task) {
        if (task.selection.hits().isEmpty()) return EvidenceSnapshot.EMPTY;
        var valid = new ArrayList<>(current(task));
        var quotes = new HashMap<RagEvidence, String>();
        for (var item : valid) {
            String excerpt = task.excerpts.get(identity(item));
            if (excerpt != null) quotes.put(item, excerpt);
        }
        valid.sort(Comparator.comparing(e -> !quotes.containsKey(e)));
        return builder(task).build(valid, quotes);
    }

    /** Assess what the model will actually see, including a changed excerpt or a withdrawn source. */
    EvidenceSnapshot present(AgentTask task) {
        int before = task.selection.hits().size();
        var snapshot = snapshot(task);
        // Revalidation may withdraw one stale hit after the initial Jev review. Keep the
        // remaining current hits instead of discarding the whole snapshot. The snapshot ID,
        // citation validation and final answer review still prevent stale references from
        // crossing the boundary, while the loop can continue with usable evidence.
        if (task.snapshot == null && task.jev != null && before != task.selection.hits().size()) {
            task.assessed = null;
            task.quality = null;
        }
        String key = snapshot.id();
        if (!task.queries.isEmpty() || !task.selection.scores().isEmpty() || !task.excerpts.isEmpty()) assess(task, snapshot);
        // Source numbers and ranking can change without yielding any new text.
        boolean progress = false;
        for (var p : snapshot.passages()) {
            String id = identity(p.source());
            progress |= task.seen.add(DigestUtil.sha256Hex(id + "\n" + task.excerpts.getOrDefault(id, "")));
        }
        task.stalled = task.snapshot != null && !progress;
        task.shown = snapshot.passages().stream().map(p -> identity(p.source())).toList();
        task.snapshot = key;
        return snapshot;
    }

    RetrievalPipeline.Quality assess(AgentTask task, EvidenceSnapshot snapshot) {
        String key = snapshot.id();
        if (task.skipJev) {
            task.quality = snapshot.passages().isEmpty()
                    ? RetrievalPipeline.Quality.EMPTY : RetrievalPipeline.Quality.SUFFICIENT;
            task.assessed = key;
            return task.quality;
        }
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
