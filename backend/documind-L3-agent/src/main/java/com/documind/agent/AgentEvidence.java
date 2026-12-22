package com.documind.agent;

import cn.hutool.crypto.digest.DigestUtil;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceBuilder;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.prompt.EvidenceSnapshot.Passage;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagEvidence.Vector;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RagRetrievalService.Selection;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.Context;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import static com.documind.rag.retrieval.RagRetrievalService.identity;

/**
 * Monotonic, append-only Evidence Ledger and progressive RAG tool execution layer.
 *
 * <p>Inspired by WeKnora's {@code modelcontext.Registry} and progressive retrieval tools:
 * every admitted passage receives a stable 1-based {@code [来源N]} index that never shifts across
 * steps; {@code search}, {@code search_batch}, {@code read}, {@code read_document}, and
 * {@code query_knowledge_graph} all admit citable passages into the same ledger and return compact
 * XML directly in tool results without evicting earlier multi-hop evidence.
 */
@Slf4j
record AgentEvidence(RagRetrievalService retrieval, RetrievalPipeline pipeline,
                     RagPromptBuilder prompts, RagChatProperties properties, AgentSources sources) {
    private static final Pattern QUOTED = Pattern.compile("[\"“]([^\"”]{2,80})[\"”]");
    private static final Pattern IDENTIFIER = Pattern.compile("\\b(?:[A-Z][A-Za-z0-9_-]{2,}|[A-Za-z]*\\d[A-Za-z0-9_-]*)\\b");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    static final int INITIAL_TOP_K = 8;
    static final int DEFAULT_FOLLOWUP_LIMIT = 8;
    static final int SINGLE_SEARCH_ADMIT = 4;
    static final int BATCH_PER_QUERY_ADMIT = 3;
    static final int BATCH_WIDE_PER_QUERY_ADMIT = 2;
    static final int MAX_LEDGER_PASSAGES = 56;
    static final int MAX_TOOL_OUTPUT_CHARS = 36_000;
    static final int MAX_PER_PASSAGE_TOOL_CHARS = 8_000;
    static final int AGENT_MAX_CONTEXT_CHARS = 400_000;
    static final int AGENT_EVIDENCE_TOKENS = 150_000;
    static final int AGENT_BYTE_BUDGET = 600_000;
    static final int MAX_RESEARCH_STEPS = 9;

    private static final long BATCH_TIMEOUT_MS = 35_000;
    private static final ThreadPoolExecutor BATCH_EXECUTOR = new ThreadPoolExecutor(
            12, 12, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(24), runnable -> {
                Thread t = new Thread(runnable, "agent-search-batch");
                t.setDaemon(true);
                return t;
            });
    static {
        BATCH_EXECUTOR.allowCoreThreadTimeOut(true);
    }

    String execute(AgentTask task, String name, JsonNode args) {
        task.tools.add(name);
        return switch (name) {
            case "search" -> search(task, args.path("query").asText().strip(),
                    args.path("mode").asText("hybrid"),
                    args.path("limit").asInt(DEFAULT_FOLLOWUP_LIMIT));
            case "search_batch" -> searchBatch(task, args);
            case "list_documents" -> sources.listDocuments(task, args.path("limit").asInt(30));
            case "read_document" -> readDocument(task, args.path("id").asText(""),
                    args.path("query").asText(""), args.path("context").asInt(2), args.path("limit").asInt(10));
            case "query_knowledge_graph" -> graphSearch(task, args.path("query").asText(""),
                    args.path("limit").asInt(10));
            case "read" -> read(task, args.path("source").asInt(), args.path("focus").asText("").strip(),
                    args.path("context").asInt(0));
            case "assess" -> assessTool(task);
            default -> throw new IllegalArgumentException("未知工具");
        };
    }

    private String assessTool(AgentTask task) {
        if (task.pendingVerifyFeedback != null && !task.pendingVerifyFeedback.isBlank()) {
            String feedback = task.pendingVerifyFeedback;
            task.pendingVerifyFeedback = null;
            return feedback;
        }
        var snap = snapshot(task);
        var quality = assess(task, snap);
        return quality.name() + "（当前已获取 " + snap.passages().size() + " 条证据，focus=" + task.focus
                + (task.failedChecks.isEmpty() ? "" : "，未通过项=" + String.join(",", task.failedChecks)) + "）";
    }

    /** Keep room for a later hop and never shrink an independent search to fit a merged batch. */
    record BatchBudget(int perQuery, int total) {}

    static BatchBudget batchBudget(AgentTask task, String mode, int count, int limit) {
        int free = MAX_LEDGER_PASSAGES - task.selection.hits().size();
        int perQuery = Math.min(limit, SINGLE_SEARCH_ADMIT);
        boolean widen = !task.noInitialLead && task.hasVectorQueries()
                && free >= Math.max(INITIAL_TOP_K, count * perQuery) + SINGLE_SEARCH_ADMIT
                && ("semantic".equals(mode) || task.failedChecks.contains("coverage")
                    || task.failedChecks.contains("sufficient"));
        if (widen) return new BatchBudget(perQuery, count * perQuery);
        int base = Math.min(limit, count >= 3 ? BATCH_WIDE_PER_QUERY_ADMIT : BATCH_PER_QUERY_ADMIT);
        return new BatchBudget(base, Math.min(INITIAL_TOP_K, count * base));
    }

    private String searchBatch(AgentTask task, JsonNode args) {
        if (isSearchBudgetExceeded(task)) {
            return notAdmitted("已达检索或证据上限，请根据已有依据作答并说明缺口。");
        }
        JsonNode values = args.path("queries");
        var raw = values.isTextual()
                ? Arrays.stream(values.asText().split("\\R"))
                .map(String::strip).filter(q -> !q.isBlank()).distinct().limit(5).toList()
                : values.isArray() ? java.util.stream.StreamSupport.stream(values.spliterator(), false)
                .map(JsonNode::asText).map(String::strip).filter(q -> !q.isBlank()).distinct().limit(5).toList()
                : List.<String>of();
        if (raw.isEmpty() || raw.size() > 4) return "queries 必须包含 1 至 4 个检索问题";
        String mode = normalizeMode(args.path("mode").asText("hybrid"));
        if (mode == null) return "mode 仅支持 hybrid、semantic 或 keyword";
        var distinct = new LinkedHashMap<String, String>();
        for (String q : raw) {
            if (q.codePointCount(0, q.length()) > 2000) return "请提供简短检索词";
            boolean literal = "keyword".equals(mode);
            if (literal && (q.lines().count() != 1 || q.length() > 256)) return "keyword 仅接受一条简短原文术语";
            String key = literal ? q : AgentTask.vectorKey(q);
            distinct.putIfAbsent(key, q);
        }
        var queries = List.copyOf(distinct.values());
        int limit = clampLimit(args.path("limit").asInt(DEFAULT_FOLLOWUP_LIMIT));

        // One wall-clock budget for all lookups. Copy the RPC cancellation context into every worker.
        var rpc = Context.current();
        long timeoutMs = Math.min(BATCH_TIMEOUT_MS, task.turn.deadline() - System.currentTimeMillis());
        if (rpc.getDeadline() != null) timeoutMs = Math.min(timeoutMs, rpc.getDeadline().timeRemaining(TimeUnit.MILLISECONDS));
        if (timeoutMs <= 0) throw new CancellationException("批量检索已超时");
        List<Callable<QueryFetch>> jobs = queries.stream()
                .<Callable<QueryFetch>>map(q -> rpc.wrap(() -> fetchSingleQuery(task, q, mode, limit))).toList();
        List<Future<QueryFetch>> results;
        try {
            results = BATCH_EXECUTOR.invokeAll(jobs, timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("批量检索被中断");
        } catch (RejectedExecutionException busy) {
            task.retrievalFailed = true;
            return notAdmitted("批量检索繁忙，请优先利用已有证据或仅查一个关键缺口。");
        }
        if (cancelled(task).getAsBoolean()) throw new CancellationException("批量检索已取消");
        var fetchedList = new ArrayList<QueryFetch>(queries.size());
        var summaries = new ArrayList<String>();
        boolean executedAny = false;
        var budget = batchBudget(task, mode, queries.size(), limit);
        int effectivePerQuery = budget.perQuery();
        int batchCap = budget.total();
        for (int i = 0; i < results.size(); i++) {
            var future = results.get(i);
            QueryFetch fetched;
            try {
                if (future.isCancelled()) task.retrievalFailed = true;
                fetched = future.isCancelled() ? QueryFetch.error("检索超时") : future.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("批量检索被中断");
            } catch (ExecutionException ex) {
                if (ex.getCause() instanceof CancellationException c) throw c;
                task.retrievalFailed = true;
                fetched = QueryFetch.error("检索暂不可用");
            }
            fetchedList.add(fetched);
            if (fetched.message() == null) {
                executedAny = true;
                recordQueryAttempt(task, queries.get(i), fetched.effectiveMode(), false);
            }
        }

        // Round-robin interleave across sub-queries so every parallel query's #1 reranked hit enters early slots.
        var newlyAdded = new ArrayList<AdmittedEntry>();
        int[] addedPerQuery = new int[queries.size()];
        int[] cursors = new int[queries.size()];
        boolean progressed = true;
        while (progressed && !isLedgerFull(task) && newlyAdded.size() < batchCap) {
            progressed = false;
            for (int i = 0; i < queries.size(); i++) {
                if (newlyAdded.size() == batchCap || isLedgerFull(task)) break;
                var fetched = fetchedList.get(i);
                if (fetched.message() != null || addedPerQuery[i] >= effectivePerQuery) continue;
                var hits = fetched.hits();
                while (cursors[i] < hits.size()) {
                    var candidate = hits.get(cursors[i]++);
                    var one = admitVectors(task, List.of(candidate), 1);
                    if (!one.isEmpty()) {
                        newlyAdded.addAll(one);
                        addedPerQuery[i]++;
                        progressed = true;
                        break;
                    }
                }
            }
        }
        for (int i = 0; i < queries.size(); i++) {
            var fetched = fetchedList.get(i);
            if (fetched.message() != null) {
                summaries.add(queries.get(i) + " -> " + fetched.message());
            } else {
                // The same passage can connect two branches. Point to the stable ledger IDs, never duplicate the body.
                String refs = locateExisting(task, fetched.hits()).stream().limit(effectivePerQuery)
                        .map(hit -> "[来源" + hit.index() + "]").collect(java.util.stream.Collectors.joining());
                summaries.add(queries.get(i) + " -> 新增 " + addedPerQuery[i] + " 条 " + refs);
            }
        }
        if (executedAny) task.searchRounds++;
        // An unavailable backend or a duplicate request is not evidence that the KB has no answer.
        if (!newlyAdded.isEmpty()) task.noProgressRounds = 0;
        else if (executedAny && fetchedList.stream().allMatch(f -> f.message() == null)) task.noProgressRounds++;

        String notice = String.join("；", summaries);
        if (newlyAdded.isEmpty() && isLedgerFull(task)) {
            notice = notice + "；证据台账已达上限（" + task.selection.hits().size() + " 条），请基于已有 [来源1.."
                    + task.selection.hits().size() + "] 整合回答";
        }
        return formatRetrievalXml("search_batch", mode, newlyAdded, task.selection.hits().size(),
                notice, newlyAdded.isEmpty());
    }

    private String search(AgentTask task, String query, String rawMode, int requestedLimit) {
        if (isSearchBudgetExceeded(task)) {
            return notAdmitted("已达检索或证据上限，请根据已有依据作答并说明缺口。");
        }
        String mode = normalizeMode(rawMode);
        if (mode == null) return "mode 仅支持 hybrid、semantic 或 keyword";
        if (query.isBlank() || query.codePointCount(0, query.length()) > 2000) return "请提供简短检索词";
        int limit = clampLimit(requestedLimit);
        if ("keyword".equals(mode)) {
            if (query.lines().count() != 1 || query.length() > 256) return "keyword 仅接受一条简短原文术语";
            String key = query.toLowerCase(Locale.ROOT);
            if (task.keywords.contains(key)) return "关键词已查，请改用其他实体词或切换 hybrid/semantic 模式";
        }
        var fetched = fetchSingleQuery(task, query, mode, limit);
        if (fetched.message() != null) return fetched.message();

        recordQueryAttempt(task, query, fetched.effectiveMode(), true);
        var added = admitVectors(task, fetched.hits(), Math.min(limit, SINGLE_SEARCH_ADMIT));
        if (added.isEmpty()) task.noProgressRounds++;
        else task.noProgressRounds = 0;
        String note = fetched.note();
        if (added.isEmpty() && isLedgerFull(task)) {
            note = "证据台账已达上限（" + task.selection.hits().size() + " 条），请基于已有 [来源1.."
                    + task.selection.hits().size() + "] 整合回答";
        }
        return formatRetrievalXml("search", fetched.effectiveMode(), added, task.selection.hits().size(),
                note, added.isEmpty());
    }

    private record QueryFetch(List<Vector> hits, String effectiveMode, String note, String message) {
        static QueryFetch ok(List<Vector> hits, String mode, String note) {
            return new QueryFetch(hits, mode, note, null);
        }
        static QueryFetch error(String message) {
            return new QueryFetch(List.of(), "hybrid", null, message);
        }
    }

    private QueryFetch fetchSingleQuery(AgentTask task, String query, String mode, int limit) {
        if ("keyword".equals(mode)) {
            String key = query.toLowerCase(Locale.ROOT);
            if (task.keywords.contains(key)) return QueryFetch.error("关键词已查");
            var hits = sources.keyword(task, query, limit);
            if (hits == null || hits.isEmpty()) {
                // Keyword index unavailable: transparently fall back to hybrid (WeKnora mode_fallback).
                if (task.alreadySearched("hybrid", query)) return QueryFetch.error("关键词索引不可用，相同问题已用 hybrid 检索");
                var fallback = freshVectors(task, List.of(query), limit, false);
                if (fallback == null) return QueryFetch.error("检索暂不可用");
                return QueryFetch.ok(fallback, "hybrid", "当前库未启用关键词索引，已自动回退到 hybrid 检索");
            }
            if (hits.get().isEmpty()) {
                return QueryFetch.ok(List.of(), "keyword", "keyword 未命中，请换用更短的专有名词/核心实体或用 hybrid 检索");
            }
            return QueryFetch.ok(hits.get().stream().map(Vector::new).toList(), "keyword", null);
        }
        boolean semanticOnly = "semantic".equals(mode);
        if (task.alreadySearched(mode, query)) {
            return QueryFetch.error("已经检索过相同问题，请改查尚未核对的实体、关系或切换检索模式");
        }
        var vectors = freshVectors(task, List.of(query), limit, semanticOnly);
        if (vectors == null) return QueryFetch.error("检索暂不可用，请根据已核实证据作答");
        if (vectors.isEmpty()) {
            return QueryFetch.ok(List.of(), mode, mode + " 未命中可见片段，请改查核心专名或使用 keyword 模式");
        }
        return QueryFetch.ok(vectors, mode, null);
    }

    private void recordQueryAttempt(AgentTask task, String query, String effectiveMode, boolean incrementRound) {
        if (incrementRound) task.searchRounds++;
        if ("keyword".equals(effectiveMode)) {
            task.keywordTried = true;
            task.keywords.add(query.toLowerCase(Locale.ROOT));
        } else {
            task.vectorQueries(effectiveMode).add(query.strip());
        }
    }

    /** Execute fresh per-query lookup (no eviction of earlier hops, no gapContext cross-encoder pollution). */
    private List<Vector> freshVectors(AgentTask task, List<String> queries, int limit, boolean semanticOnly) {
        var fresh = pipeline.searchFresh(task.turn.kbIds(), queries, task.asOf, cancelled(task), limit, semanticOnly,
                task.selection.hits());
        if (fresh != null && fresh.isPresent()) return fresh.get();
        // Batch workers only set this flag. It is never cleared during a turn.
        task.retrievalFailed = true;
        return null;
    }

    String lookup(AgentTask task, List<String> queries) {
        var vectors = freshVectors(task, queries, INITIAL_TOP_K, false);
        if (vectors == null) return "补查暂不可用，请根据已核实的证据作答";
        task.searchRounds++;
        task.queries.addAll(queries);
        var added = admitVectors(task, vectors, INITIAL_TOP_K);
        if (added.isEmpty()) task.noProgressRounds++;
        else task.noProgressRounds = 0;
        return formatRetrievalXml("search", "hybrid", added, task.selection.hits().size(), null, added.isEmpty());
    }

    /**
     * Build the first complete evidence snapshot before Jev Intake routing.
     * Retrieves top {@link #INITIAL_TOP_K} ranked passages and admits them as [来源1..K].
     */
    EvidenceSnapshot initial(AgentTask task) {
        if (!task.selection.hits().isEmpty()) return snapshot(task);
        var queries = initialQueries(task.turn.question());
        if (queries.isEmpty()) return EvidenceSnapshot.EMPTY;
        var vectors = freshVectors(task, queries, INITIAL_TOP_K, false);
        if (vectors == null) {
            var preview = preview(task);
            if (!preview.passages().isEmpty()) {
                var pv = preview.passages().stream().map(item -> (Vector) item.source()).toList();
                task.selection = Selection.unranked(pv);
                pv.forEach(v -> task.contentSignatures.add(contentSignature(v.content())));
                task.shown = pv.stream().map(RagRetrievalService::identity).toList();
                task.assessed = null;
                task.quality = null;
            }
            return preview;
        }
        task.searchRounds++;
        task.queries.addAll(queries);
        admitVectors(task, vectors, INITIAL_TOP_K);
        return snapshot(task);
    }

    private String readDocument(AgentTask task, String handle, String query, int radius, int limit) {
        var result = sources.readDocumentHits(task, handle, query, radius, limit);
        if (result == null) return "文档没有匹配正文，请调整 query 或增大 context";
        if (result.error() != null) return result.error();
        if (result.hits().isEmpty()) return "文档没有匹配正文，请调整 query 或增大 context";
        var vectors = result.hits().stream().map(Vector::new).toList();
        var admitted = admitVectors(task, vectors, Math.min(limit, 10));
        if (!admitted.isEmpty()) {
            task.noProgressRounds = 0;
            return formatRetrievalXml("read_document", "deep_read", admitted, task.selection.hits().size(), null, false);
        }
        // Even if all chunks were already in the ledger, show their existing [来源N] entries cleanly.
        var existing = locateExisting(task, vectors);
        return formatRetrievalXml("read_document", "deep_read", existing, task.selection.hits().size(),
                "所读分块已在当前证据列表中，保留原来源编号", false);
    }

    private String graphSearch(AgentTask task, String query, int limit) {
        if (query == null || query.isBlank()) return "请提供实体或关系查询";
        var hits = sources.graphSearchHits(task, query, limit);
        if (hits.isEmpty()) return "当前知识库没有可用的图谱实体命中";
        var vectors = hits.stream().map(Vector::new).toList();
        var admitted = admitVectors(task, vectors, Math.min(limit, 10));
        if (!admitted.isEmpty()) {
            task.noProgressRounds = 0;
            return formatRetrievalXml("query_knowledge_graph", "graph", admitted, task.selection.hits().size(), null, false);
        }
        var existing = locateExisting(task, vectors);
        return formatRetrievalXml("query_knowledge_graph", "graph", existing, task.selection.hits().size(),
                "图谱命中分块已在当前证据列表中", false);
    }

    private String read(AgentTask task, int index, String focus, int radius) {
        if (radius < 0 || radius > 4 || focus.length() > 256) return "context 取 0 至 4，focus 限 256 字符";
        var snap = snapshot(task);
        int maxIdx = Math.max(task.shown.size(), snap.passages().size());
        if (index < 1 || index > maxIdx) return "请使用当前上下文中存在的来源编号（1 至 " + maxIdx + "）";
        String key = index <= task.shown.size()
                ? task.shown.get(index - 1)
                : identity(snap.passages().get(index - 1).source());
        return readKey(task, key, focus, radius);
    }

    private String readKey(AgentTask task, String key, String focus, int radius) {
        var snap = snapshot(task);
        Passage passage = null;
        int sourceNumber = -1;
        for (int i = 0; i < snap.passages().size(); i++) {
            var p = snap.passages().get(i);
            if (identity(p.source()).equals(key)) {
                passage = p;
                sourceNumber = i + 1;
                break;
            }
        }
        if (passage == null) return "来源已更新，请重新检索";
        String content = passage.source().content();
        int offset = focus.isEmpty() ? 0 : content.indexOf(focus);
        if (offset < 0 || radius > 0) {
            var anchor = ((Vector) passage.source()).hit();
            var hits = sources.read(task, anchor, offset < 0 ? focus : "", radius);
            if (hits == null || hits.isEmpty()) return "该文档未找到更多匹配原文。请换用文中短语或调整 context。";
            var vectors = hits.stream().map(Vector::new).toList();
            var admitted = admitVectors(task, vectors, 8);
            if (!admitted.isEmpty()) {
                task.noProgressRounds = 0;
                return formatRetrievalXml("read", "deep_read", admitted, task.selection.hits().size(), null, false);
            }
            var existing = locateExisting(task, vectors);
            return formatRetrievalXml("read", "deep_read", existing, task.selection.hits().size(),
                    "相邻分块已在当前证据列表中", false);
        }
        if (content.equals(passage.citation().snippet())) {
            // Already shown in full: if caller didn't specify focus/context, proactively hint or return notice.
            return "当前来源 [来源" + sourceNumber + "] 已展示全文。如需查看相邻段落请传 context=2。";
        }
        int position = content.codePointCount(0, offset);
        int length = content.codePointCount(0, content.length());
        int window = Math.min(2400, properties.getMaxContextChars() < 2400 ? 1200 : 2400);
        int begin = Math.max(0, Math.min(length - window, position - window / 3));
        String excerpt = content.substring(content.offsetByCodePoints(0, begin),
                content.offsetByCodePoints(0, Math.min(length, begin + window)));
        task.excerpts.put(key, excerpt);
        task.evidenceVersion++;
        task.noProgressRounds = 0;
        var entry = new AdmittedEntry(sourceNumber, (Vector) passage.source(), excerpt);
        return formatRetrievalXml("read", "excerpt", List.of(entry), task.selection.hits().size(),
                "已定位原文并更新 [来源" + sourceNumber + "] 展示窗口", false);
    }

    private record AdmittedEntry(int index, Vector vector, String displayContent) {}

    private static boolean isLedgerFull(AgentTask task) {
        return task.selection.hits().size() >= MAX_LEDGER_PASSAGES;
    }

    /**
     * Append newly discovered unique passages monotonically to {@code task.selection}, never evicting
     * or renumbering previously admitted {@code [来源N]} entries.
     */
    private List<AdmittedEntry> admitVectors(AgentTask task, List<Vector> candidates, int maxAdd) {
        if (candidates == null || candidates.isEmpty()) return List.of();
        var list = new ArrayList<>(task.selection.hits());
        var existingIds = new HashSet<String>(list.size() * 2);
        // A restored selection may predate the signature set. Otherwise every admitted hit already
        // has its signature, including during the inner round-robin loop of search_batch.
        boolean seedSignatures = task.contentSignatures.size() < list.size();
        for (Vector existing : list) {
            existingIds.add(identity(existing));
            if (seedSignatures) task.contentSignatures.add(contentSignature(existing.content()));
        }
        var scores = new LinkedHashMap<>(task.selection.scores());
        var bridges = new ArrayList<>(task.selection.bridges());
        var admitted = new ArrayList<AdmittedEntry>();

        for (Vector candidate : candidates) {
            if (list.size() >= MAX_LEDGER_PASSAGES || admitted.size() >= maxAdd) break;
            if (candidate == null || candidate.content() == null || candidate.content().isBlank()) continue;
            String id = identity(candidate);
            if (!existingIds.add(id)) continue;
            if (!task.contentSignatures.add(contentSignature(candidate.content()))) continue;
            list.add(candidate);
            int assignedIndex = list.size();
            double sc = candidate.hit().score() != null ? candidate.hit().score() : 0.0;
            scores.putIfAbsent(id, sc);
            admitted.add(new AdmittedEntry(assignedIndex, candidate, candidate.content()));
        }
        if (!admitted.isEmpty()) {
            task.selection = new Selection(List.copyOf(list), scores, List.copyOf(bridges));
            task.evidenceVersion++;
            task.assessed = null;
            task.shown = list.stream().map(RagRetrievalService::identity).toList();
        }
        return admitted;
    }

    private List<AdmittedEntry> locateExisting(AgentTask task, List<Vector> candidates) {
        var hits = task.selection.hits();
        var indexById = new HashMap<String, Integer>();
        for (int i = 0; i < hits.size(); i++) {
            indexById.put(identity(hits.get(i)), i + 1);
        }
        var out = new ArrayList<AdmittedEntry>();
        var seen = new HashSet<Integer>();
        for (Vector v : candidates) {
            Integer idx = indexById.get(identity(v));
            if (idx != null && seen.add(idx)) {
                out.add(new AdmittedEntry(idx, hits.get(idx - 1), hits.get(idx - 1).content()));
            }
        }
        return out;
    }

    /** WeKnora-style compact XML tool output carrying full newly admitted [来源N] passages directly. */
    private static String formatRetrievalXml(String tool, String mode, List<AdmittedEntry> entries,
                                             int totalSources, String notice, boolean emptyAdded) {
        var out = new StringBuilder(2048);
        out.append("<retrieval tool=\"").append(tool)
                .append("\" mode=\"").append(mode)
                .append("\" returned=\"").append(entries.size())
                .append("\" total_sources=\"").append(totalSources)
                .append("\">\n");
        if (notice != null && !notice.isBlank()) {
            out.append("<notice>").append(escapeXml(notice)).append("</notice>\n");
        }
        if (emptyAdded && entries.isEmpty()) {
            out.append("<hint>未新增原文。仅在有明确新线索时再查，已核实的部分可直接作答，缺少依据时简述缺口。</hint>\n");
        }
        int budget = MAX_TOOL_OUTPUT_CHARS;
        int perItemCap = entries.isEmpty() ? MAX_PER_PASSAGE_TOOL_CHARS
                : Math.min(MAX_PER_PASSAGE_TOOL_CHARS, budget / entries.size());
        int omitted = 0;
        for (var entry : entries) {
            if (budget <= 200) {
                omitted++;
                continue;
            }
            var hit = entry.vector().hit();
            String rawBody = entry.displayContent() == null ? "" : entry.displayContent();
            int allowed = Math.min(perItemCap, budget);
            int rawCodePoints = rawBody.codePointCount(0, rawBody.length());
            String body = truncateCodePoints(rawBody, allowed);
            boolean clipped = rawCodePoints > allowed;
            StringBuilder block = new StringBuilder(body.length() + 192);
            block.append("<context id=\"来源").append(entry.index())
                    .append("\" doc=\"").append(escapeAttr(hit.docName()))
                    .append("\" type=\"").append(escapeAttr(hit.fileType())).append("\">\n")
                    .append(escapeXml(body));
            if (clipped) {
                block.append("\n...[片段较长已截断，可调用 read(source=").append(entry.index())
                        .append(", focus=\"关键词\") 查看完整原文]");
            }
            block.append("\n</context>\n");
            out.append(block);
            budget -= body.codePointCount(0, body.length());
        }
        if (omitted > 0) {
            out.append("<omitted count=\"").append(omitted).append("\" reason=\"tool_output_budget\"/>\n");
        }
        out.append("</retrieval>");
        return out.toString();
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
        // Use generous Agent-only budgets in production so 4096-char chunks aren't truncated,
        // while preserving small test budgets (e.g. config.setMaxContextChars(1800)) and leaving QUICK untouched.
        if (properties.getMaxContextChars() < 10_000) {
            return prompts.evidenceBuilder(task.turn.question(), task.turn.attachments().text());
        }
        var agentProps = new RagChatProperties();
        agentProps.setMaxContextChars(Math.max(properties.getMaxContextChars(), AGENT_MAX_CONTEXT_CHARS));
        agentProps.setEvidenceTokens(Math.max(properties.getEvidenceTokens(), AGENT_EVIDENCE_TOKENS));
        agentProps.setTwoTierRenderingEnabled(false);
        // Never reorder passages chronologically in Agent mode so monotonic [来源1..N] numbers stay stable!
        agentProps.setChronologicalReorderEnabled(false);
        return new EvidenceBuilder(agentProps, task.turn.question(), AGENT_BYTE_BUDGET);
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
        String seed = !task.semanticQueries.isEmpty() ? task.semanticQueries.get(task.semanticQueries.size() - 1)
                : task.queries.isEmpty() ? task.turn.question()
                : task.queries.get(task.queries.size() - 1);
        if (!task.keywordTried) {
            for (String candidate : keywordCandidates(seed)) {
                var hits = sources.keyword(task, candidate, DEFAULT_FOLLOWUP_LIMIT);
                if (hits != null && hits.isPresent() && !hits.get().isEmpty()) {
                    task.keywordTried = true;
                    task.keywords.add(candidate.toLowerCase(Locale.ROOT));
                    var added = admitVectors(task, hits.get().stream().map(Vector::new).toList(), 4);
                    if (!added.isEmpty()) return true;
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
                    var added = admitVectors(task, hits.stream().map(Vector::new).toList(), 4);
                    if (!added.isEmpty()) return true;
                }
            }
        }
        return false;
    }

    private static List<String> keywordCandidates(String text) {
        var result = new LinkedHashSet<String>();
        var matcher = QUOTED.matcher(text);
        while (matcher.find() && result.size() < 3) result.add(matcher.group(1).strip());
        var terms = new LinkedHashSet<String>();
        matcher = IDENTIFIER.matcher(text);
        while (matcher.find()) terms.add(matcher.group());
        for (String term : AgentSources.extractDistinctTerms(String.join(" ", terms))) {
            if (result.size() >= 3) break;
            result.add(term);
        }
        return result.stream().filter(item -> item.length() >= 2 && item.length() <= 256).toList();
    }

    EvidenceSnapshot snapshot(AgentTask task) {
        if (task.selection.hits().isEmpty()) return EvidenceSnapshot.EMPTY;
        // Preserve monotonic insertion order — NEVER re-sort and shift [来源N] indices!
        var valid = new ArrayList<>(current(task));
        var quotes = new HashMap<RagEvidence, String>();
        for (var item : valid) {
            String excerpt = task.excerpts.get(identity(item));
            if (excerpt != null) quotes.put(item, excerpt);
        }
        return builder(task).build(valid, quotes);
    }

    /** Assess what the model will actually see, including a changed excerpt or a withdrawn source. */
    EvidenceSnapshot present(AgentTask task) {
        int before = task.selection.hits().size();
        var snapshot = snapshot(task);
        if (task.snapshot == null && task.jev != null && before != task.selection.hits().size()) {
            task.assessed = null;
            task.quality = null;
        }
        String key = snapshot.id();
        if (task.hasVectorQueries() || !task.selection.scores().isEmpty() || !task.excerpts.isEmpty()) {
            assess(task, snapshot);
        }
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

    private static boolean isSearchBudgetExceeded(AgentTask task) {
        return isLedgerFull(task) || task.searchRounds >= MAX_RESEARCH_STEPS || task.noProgressRounds >= 3;
    }

    private static String notAdmitted(String reason) {
        return "<error code=\"DECISION_TOOL_NOT_ADMITTED\">" + escapeXml(reason) + "</error>";
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) return "hybrid";
        String m = raw.trim().toLowerCase(Locale.ROOT);
        return switch (m) {
            case "hybrid", "semantic", "keyword" -> m;
            default -> null;
        };
    }

    private int clampLimit(int requested) {
        if (requested <= 0) return DEFAULT_FOLLOWUP_LIMIT;
        return Math.max(1, Math.min(requested, 20));
    }

    static String contentSignature(String content) {
        if (content == null) return "";
        String normalized = WHITESPACE.matcher(content.trim().toLowerCase(Locale.ROOT)).replaceAll(" ");
        return DigestUtil.md5Hex(normalized);
    }

    private static String truncateCodePoints(String text, int maxCp) {
        if (text == null || text.isEmpty() || maxCp <= 0) return "";
        int cp = text.codePointCount(0, text.length());
        if (cp <= maxCp) return text;
        return text.substring(0, text.offsetByCodePoints(0, maxCp)) + "...";
    }

    private static String escapeAttr(String s) {
        if (s == null) return "";
        return escapeXml(s).replace("\"", "&quot;").replace("'", "&apos;");
    }

    static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static BooleanSupplier cancelled(AgentTask task) {
        Context rpc = Context.current();
        return () -> rpc.isCancelled() || Thread.currentThread().isInterrupted()
                || task.turn.deadline() <= System.currentTimeMillis();
    }
}
