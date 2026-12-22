package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.kb.service.impl.Sag2LexicalTokenizer;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.EvidenceBuilder;
import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.prompt.RagCitation;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService.Selection;
import com.documind.rag.service.QueryRewriteService;
import com.documind.rag.service.QueryRewriteService.QueryIntent;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.repository.chat.*;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.rerank.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** One policy for live questions and administrative replay. No answer generation or history writes. */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetrievalPipeline {
    private final RagRetrievalService retrieval;
    private final QueryTermNormalizer terms;
    private final QueryRewriteService rewrite;
    private final RagPromptBuilder prompts;
    private final JevDecisionClient judge;
    private final ResourceLimiter limits;
    private final ChatClient client;
    private final AiModelProperties models;
    private final RagChatProperties config;

    public record Control(BooleanSupplier cancelled, AtomicReference<ChatClient.Call> active) {
        public static Control replay() {
            return new Control(Thread.currentThread()::isInterrupted, new AtomicReference<>());
        }

        public void check() {
            if (cancelled.getAsBoolean()) throw new CancellationException("任务已结束");
        }
    }

    public record Plan(String question, QueryIntent intent, List<String> queries, boolean fixed) {
        public static Plan fixed(String question, List<String> queries) {
            return new Plan(question, QueryIntent.KB_SEARCH, queries, true);
        }
    }
    public record Options(List<Kind> kinds, String draft, int topK, OffsetDateTime asOf, String attachments) {}
    public enum Quality { EMPTY, PARTIAL, SUFFICIENT, UNCHECKED }
    public record Result(EvidenceSnapshot snapshot, Quality quality, List<String> followUp) {}

    private String normalize(String question) {
        try { return terms.normalize(question); }
        catch (RuntimeException unavailable) {
            log.warn("Term normalization unavailable");
            return question;
        }
    }

    public Plan plan(String question, List<ChatMessage> turns, boolean attachment, Control control) {
        control.check();
        String normalized = normalize(question);
        String model = models.getChat().getDefaultModel();
        if (!config.isIntentRoutingEnabled()) {
            if (config.isQueryRewriteEnabled() && !turns.isEmpty()
                    && !Boolean.FALSE.equals(decide(JevTaskType.CONTEXT_DEPENDENCY, normalized,
                    turns.stream().map(m -> m.role() + " " + m.content()).toList()))) {
                normalized = rewrite.standalone(normalized, turns, model, request -> invoke(request, control));
            }
            return new Plan(normalized, QueryIntent.KB_SEARCH, List.of(normalized), false);
        }
        var parsed = rewrite.understand(normalized, turns, attachment, model, request -> invoke(request, control));
        if (parsed == null || parsed.queries() == null || parsed.queries().isEmpty())
            return new Plan(normalized, QueryIntent.KB_SEARCH, List.of(normalized), false);
        var intent = parsed.intent();
        if (intent == null || (intent == QueryIntent.ATTACHMENT_ONLY && !attachment)
                || (intent == QueryIntent.SUMMARIZE && turns.isEmpty())) intent = QueryIntent.KB_SEARCH;
        return new Plan(question, intent, parsed.queries(), false);
    }

    public Result search(Plan plan, List<String> ids, Options options, RetrievalDiagnostics diagnostics, Control control) {
        control.check();
        if (plan.intent() != QueryIntent.KB_SEARCH) {
            diagnostics.stop("SKIP_" + plan.intent());
            return new Result(EvidenceSnapshot.EMPTY, Quality.EMPTY, List.of());
        }
        var builder = prompts.evidenceBuilder(plan.question(), options.attachments());
        int topK = options.topK() > 0 ? Math.min(options.topK(), 100) : config.getTopK();
        var asOf = options.asOf() == null ? OffsetDateTime.now(ZoneOffset.UTC) : options.asOf();
        var kinds = options.kinds() == null ? config.getFeedbackKinds() : options.kinds();
        var scope = ids.stream().distinct().toList();
        if (plan.fixed() || !judge.isEnabled()) {
            var targets = scope.stream().map(id -> new RagRetrievalService.Target(id, plan.queries(), options.topK())).toList();
            var evidence = retrieval.retrieveRouted(targets, control.cancelled(), kinds, options.draft(), diagnostics, asOf);
            control.check();
            var snapshot = builder.build(evidence, Map.of());
            Quality quality = snapshot.passages().isEmpty() ? Quality.EMPTY : Quality.UNCHECKED;
            diagnostics.snapshot(snapshot);
            diagnostics.round("STANDARD", plan.queries(), quality.name(), evidence, List.of());
            diagnostics.stop(plan.fixed() ? "FIXED_QUERIES" : !config.isFollowUpEnabled() ? "FOLLOW_UP_DISABLED" : "JEV_DISABLED");
            control.check();
            return new Result(snapshot, quality, List.of());
        }
        var session = retrieval.open(control.cancelled(), kinds, options.draft(), diagnostics, asOf);
        return new Run(plan, scope, topK, diagnostics, control, session, builder, false).execute();
    }

    public record Round(Selection selection, EvidenceSnapshot snapshot, Quality quality) {}

    /** One ranked lookup for an external planner. Never rewrites history, invokes MinimalAgent or generates text. */
    public Optional<Round> lookup(List<String> ids, List<String> queries, OffsetDateTime asOf, EvidenceBuilder builder,
                                  Selection prior, Map<String, String> excerpts, BooleanSupplier cancelled) {
        return lookup(ids, queries, asOf, builder, prior, excerpts, cancelled, config.getTopK());
    }

    public Optional<Round> lookup(List<String> ids, List<String> queries, OffsetDateTime asOf, EvidenceBuilder builder,
                                  Selection prior, Map<String, String> excerpts, BooleanSupplier cancelled, int requestedTopK) {
        return lookup(ids, queries, asOf, builder, prior, excerpts, cancelled, requestedTopK, false);
    }

    public Optional<Round> lookup(List<String> ids, List<String> queries, OffsetDateTime asOf, EvidenceBuilder builder,
                                  Selection prior, Map<String, String> excerpts, BooleanSupplier cancelled,
                                  int requestedTopK, boolean semanticOnly) {
        var control = new Control(cancelled, new AtomicReference<>());
        control.check();
        var scope = ids.stream().distinct().toList();
        var diagnostics = RetrievalDiagnostics.online(false);
        // Agent-side lookup uses the normal cross-encoder reranker and defers JEV
        // sufficiency checks to the Agent hook. This avoids duplicate JEV pressure
        // on the ReAct path while QUICK keeps its existing JEV policy.
        var session = retrieval.open(cancelled, config.getFeedbackKinds(), null, diagnostics, asOf, false, semanticOnly);
        var plan = Plan.fixed(builder.question(), queries.stream().map(this::normalize).distinct().toList());
        int topK = Math.max(1, Math.min(requestedTopK, 100));
        var run = new Run(plan, scope, topK, diagnostics, control, session, builder, false);
        run.evidence = session.restore(scope, prior);
        for (var item : run.evidence) {
            String quote = excerpts.get(RagRetrievalService.identity(item));
            if (quote != null) run.quotes.put(item, quote);
        }
        // A preview is not a scored round. Expand against the original question before filling individual gaps.
        boolean expand = prior.scores().isEmpty() || run.evidence.isEmpty();
        if (!run.search(expand ? Step.EXPAND : Step.SEARCH, plan.queries(), expand ? run.evidence : List.of()))
            return Optional.empty();
        return Optional.of(new Round(session.selection(run.evidence), run.snapshot, run.quality));
    }

    /**
     * Fresh per-query ranked lookup for the Agent's monotonic evidence ledger.
     * Ranks candidates purely against the focused sub-query without mixing or evicting earlier hops.
     */
    public Optional<List<RagEvidence.Vector>> searchFresh(List<String> ids, List<String> queries,
                                                          OffsetDateTime asOf, BooleanSupplier cancelled,
                                                          int requestedTopK, boolean semanticOnly) {
        return searchFresh(ids, queries, asOf, cancelled, requestedTopK, semanticOnly, List.of());
    }

    public Optional<List<RagEvidence.Vector>> searchFresh(List<String> ids, List<String> queries,
                                                          OffsetDateTime asOf, BooleanSupplier cancelled,
                                                          int requestedTopK, boolean semanticOnly,
                                                          List<RagEvidence.Vector> shown) {
        var control = new Control(cancelled, new AtomicReference<>());
        control.check();
        var scope = ids.stream().distinct().toList();
        var normalized = queries.stream().map(this::normalize).filter(q -> !q.isBlank()).distinct().toList();
        if (scope.isEmpty() || normalized.isEmpty()) return Optional.of(List.of());
        var diagnostics = RetrievalDiagnostics.online(false);
        var session = retrieval.open(cancelled, config.getFeedbackKinds(), null, diagnostics, asOf, true, semanticOnly);
        session.excludeShown(shown);
        int topK = Math.max(1, Math.min(requestedTopK, 50));
        var targets = scope.stream().map(id -> new RagRetrievalService.Target(id, normalized, topK)).toList();
        try {
            var hits = session.search(targets, false, null, List.of());
            if (hits.isEmpty() && diagnostics.isDegraded()) return Optional.empty();
            return Optional.of(hits.stream()
                    .filter(RagEvidence.Vector.class::isInstance)
                    .map(RagEvidence.Vector.class::cast)
                    .toList());
        } catch (CancellationException cancelledCall) {
            throw cancelledCall;
        } catch (RuntimeException unavailable) {
            log.warn("Agent fresh lookup failed ({})", unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private enum Step { STANDARD, QUICK, EXPAND, PLAN_SEARCH, SEARCH }

    /** Mutable state lives only for one execution, shared by the planner and the bounded tool loop. */
    @RequiredArgsConstructor
    private final class Run {
        final Plan plan;
        final List<String> ids;
        final int topK;
        final RetrievalDiagnostics diagnostics;
        final Control control;
        final RagRetrievalService.Session session;
        final EvidenceBuilder builder;
        final boolean skipJev;
        final Map<RagEvidence, String> quotes = new LinkedHashMap<>();
        final Map<String, Quality> assessments = new HashMap<>();
        final Set<String> seen = new HashSet<>();
        final Set<String> tried = new LinkedHashSet<>();
        final List<String> followUp = new ArrayList<>();
        List<RagEvidence> evidence = List.of();
        EvidenceSnapshot snapshot = EvidenceSnapshot.EMPTY;
        Quality quality = Quality.EMPTY;
        boolean skipExpansion;
        double overlap;

        Result execute() {
            if (!config.isFollowUpEnabled()) {
                search(Step.STANDARD, plan.queries(), List.of());
                return finish("FOLLOW_UP_DISABLED");
            }
            tried.addAll(plan.queries());
            search(Step.QUICK, plan.queries(), List.of());
            if (quality == Quality.SUFFICIENT) return finish("SUFFICIENT");
            if (!skipExpansion || pressure() >= .85) {
                if (!search(Step.EXPAND, plan.queries(), List.of())) return finish("RECALL_UNAVAILABLE");
                if (quality == Quality.SUFFICIENT) return finish("SUFFICIENT");
            }
            if (quality == Quality.UNCHECKED) return finish("JEV_UNAVAILABLE");
            if (pressure() >= .85) return finish("LOAD_LIMIT");
            var agent = new MinimalAgent(config, plan.question(), models.getChat().getDefaultModel(),
                    request -> invoke(request, control));
            return finish(refine(agent));
        }

        String refine(MinimalAgent agent) {
            int stale = 0;
            List<RagEvidence> opened = List.of();
            // Step zero plans a batch of missing facts. Later steps can inspect and revise that plan.
            for (int step = 0; step <= config.getMinimalAgentMaxSteps(); step++) {
                control.check();
                double load = pressure();
                if (load >= .85 || (step > 0 && load >= .60)) return "LOAD_LIMIT";
                if (step > 0 && !config.isMinimalAgentEnabled()) return "AGENT_DISABLED";
                boolean tools = config.isMinimalAgentEnabled() && load < .60;
                var decision = agent.next(tried, snapshot, opened, tools);
                control.check();
                opened = List.of();
                diagnostics.missing(decision.missing());
                quotes.putAll(decision.quotes());
                switch (decision.action()) {
                    case "finish" -> {
                        if (!decision.items().isEmpty() || !decision.quotes().isEmpty()) {
                            prioritize(decision.items(), false);
                            assess(false);
                        }
                        diagnostics.round("FINISH", List.of(), quality.name(), evidence, List.of());
                        return quality == Quality.SUFFICIENT ? "SUFFICIENT" : "AGENT_FINISH";
                    }
                    case "read" -> {
                        opened = session.current(decision.items());
                        diagnostics.round("READ", List.of(), quality.name(), evidence, opened);
                        if (opened.isEmpty()) return "NO_NEW_HANDLES";
                    }
                    case "search" -> {
                        int budget = Math.min(config.getMaxSearchQuestions(), load < .60 ? 3 : 2);
                        var queries = new ArrayList<String>();
                        for (var query : decision.queries()) {
                            if (tried.stream().anyMatch(q -> q.equalsIgnoreCase(query))) continue;
                            tried.add(query);
                            queries.add(query);
                            if (queries.size() == budget) break;
                        }
                        if (queries.isEmpty()) return "NO_NEW_QUERIES";
                        if (pressure() >= (step == 0 ? .85 : .60)) return "LOAD_LIMIT";
                        int before = seen.size();
                        followUp.addAll(queries);
                        if (!search(step == 0 ? Step.PLAN_SEARCH : Step.SEARCH, queries, decision.items()))
                            return "RECALL_UNAVAILABLE";
                        if (quality == Quality.SUFFICIENT) return "SUFFICIENT";
                        if (quality == Quality.UNCHECKED) return "JEV_UNAVAILABLE";
                        stale = seen.size() == before ? stale + 1 : 0;
                        if (stale == 2) return "NO_PROGRESS";
                        if (step > 0 && overlap >= config.getMinimalAgentOverlapStopThreshold()) return "OVERLAP_PLATEAU";
                    }
                    default -> { return decision.action(); }
                }
            }
            return "STEP_LIMIT";
        }

        boolean search(Step step, List<String> queries, List<RagEvidence> keep) {
            boolean quick = step == Step.QUICK;
            boolean supplement = step == Step.PLAN_SEARCH || step == Step.SEARCH;
            control.check();
            diagnostics.begin(supplement);
            var targets = ids.stream().map(id -> new RagRetrievalService.Target(id, queries, topK)).toList();
            var previous = evidence;
            try {
                evidence = session.search(targets, quick, supplement ? plan.question() : null, previous);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException unavailable) {
                if (previous.isEmpty()) throw unavailable;
                control.check();
                log.warn("Optional retrieval {} failed ({})", step, unavailable.getClass().getSimpleName());
                diagnostics.degraded();
                diagnostics.round(step.name(), queries, quality.name(), previous, List.of());
                return false;
            }
            if (!quick && evidence.isEmpty() && !previous.isEmpty()) evidence = session.current(previous);
            if (!keep.isEmpty() || !quotes.isEmpty()) prioritize(keep, true);
            var priorIds = previous.stream().map(RagRetrievalService::identity).collect(Collectors.toSet());
            overlap = evidence.isEmpty() ? 0 : evidence.stream().map(RagRetrievalService::identity)
                    .filter(priorIds::contains).count() / (double) evidence.size();
            diagnostics.record("selected", evidence);
            evidence.forEach(e -> seen.add(RagRetrievalService.identity(e)));
            assess(quick);
            diagnostics.round(step.name(), queries, quality.name(), evidence, List.of());
            return true;
        }

        void prioritize(List<RagEvidence> items, boolean keepFresh) {
            var ranked = new LinkedHashSet<RagEvidence>();
            ranked.addAll(quotes.keySet());
            if (keepFresh && !evidence.isEmpty()) ranked.add(evidence.get(0));
            ranked.addAll(items);
            ranked.addAll(evidence);
            evidence = session.current(List.copyOf(ranked)).stream().limit(topK).toList();
        }

        void updateSnapshot() {
            snapshot = builder.build(evidence, quotes);
            diagnostics.snapshot(snapshot);
        }

        void assess(boolean quick) {
            control.check();
            updateSnapshot();
            if (snapshot.passages().isEmpty()) {
                quality = Quality.EMPTY;
            } else if (skipJev) {
                diagnostics.assessment("RERANK");
                quality = Quality.SUFFICIENT;
            } else if (quick && fast()) {
                diagnostics.assessment("STATISTICAL");
                quality = Quality.SUFFICIENT;
            } else {
                var key = snapshot.id();
                diagnostics.assessment(assessments.containsKey(key) ? "CACHED" : "JEV");
                quality = assessments.computeIfAbsent(key, ignored -> judgeEvidence(plan.question(), snapshot));
            }
            control.check();
        }

        boolean fast() {
            var tokens = Sag2LexicalTokenizer.tokenizeQuery(plan.question());
            var text = snapshot.citations().stream().map(RagCitation::snippet).collect(Collectors.joining("\n")).toLowerCase(Locale.ROOT);
            double coverage = tokens.isEmpty() ? 0 : tokens.stream().filter(text::contains).count() / (double) tokens.size();
            double similarity = snapshot.citations().stream().map(RagCitation::distance)
                    .filter(Objects::nonNull).mapToDouble(d -> 1 - d).max().orElse(-1);
            skipExpansion = similarity > -1 && similarity < config.getSkipL1Similarity()
                    && coverage < config.getSkipL1Coverage() && !diagnostics.isDegraded();
            return config.isStatisticalPassEnabled() && !diagnostics.isDegraded() && plan.queries().size() == 1
                    && diagnostics.agreement() >= config.getFastAgreement()
                    && similarity >= config.getFastSimilarity() && coverage >= config.getFastCoverage()
                    && !plan.question().matches("(?is).*(对比|区别|分别|总结|以及|和|比较|compare|difference| and |[；;]).*");
        }

        Result finish(String reason) {
            control.check();
            if (quality == Quality.UNCHECKED) {
                quality = Quality.PARTIAL;
                reason = "JEV_UNAVAILABLE";
            }
            var valid = session.current(evidence);
            if (!valid.equals(evidence)) {
                evidence = valid;
                updateSnapshot();
                quality = snapshot.passages().isEmpty() ? Quality.EMPTY : Quality.PARTIAL;
                reason = "SOURCE_CHANGED";
                diagnostics.round("REVALIDATE", List.of(), quality.name(), evidence, List.of());
            }
            diagnostics.finalSelection(evidence);
            diagnostics.stop(reason);
            session.resolve();
            control.check();
            return new Result(snapshot, quality, List.copyOf(followUp));
        }
    }

    private double pressure() {
        return Math.max(Math.max(limits.chat.pressure(), limits.jev.pressure()),
                Math.max(limits.database.pressure(), limits.embedding.pressure()));
    }

    public List<RagCitation> citations(Result result) {
        return usable(result) ? result.snapshot().citations() : List.of();
    }

    /** Re-check the exact sources after generation, before any citation is released to the client. */
    public boolean sourcesCurrent(List<String> ids, EvidenceSnapshot snapshot, Control control) {
        control.check();
        var selected = snapshot.passages().stream().map(EvidenceSnapshot.Passage::source).toList();
        return !selected.isEmpty() && selected.equals(retrieval.revalidate(ids, selected,
                OffsetDateTime.now(ZoneOffset.UTC), control.cancelled()));
    }

    public boolean usable(Result result) {
        return !result.snapshot().passages().isEmpty() && result.quality() != Quality.PARTIAL;
    }

    public Quality judgeEvidence(String question, EvidenceSnapshot snapshot) {
        if (snapshot.passages().isEmpty()) return Quality.EMPTY;
        Boolean enough = decide(JevTaskType.EVIDENCE_SUFFICIENCY, question, snapshot.contexts());
        return enough == null ? Quality.UNCHECKED : enough ? Quality.SUFFICIENT : Quality.PARTIAL;
    }

    private Boolean decide(JevTaskType task, String question, List<String> context) {
        if (!judge.isEnabled()) return null;
        try { return judge.decide(task, question, context); }
        catch (CancellationException cancelled) { throw cancelled; }
        catch (RuntimeException unavailable) { log.warn("JEV {} unavailable", task); return null; }
    }

    private String invoke(ChatRequest request, Control control) {
        return limits.chat.call(() -> {
            control.check();
            var call = client.newCall(request);
            control.active().set(call);
            var text = new StringBuilder();
            try {
                control.check();
                call.execute(delta -> {
                    control.check();
                    if (text.length() + delta.length() > 12000) throw new ClientException("中间模型输出过长");
                    text.append(delta);
                });
                control.check();
                return text.toString();
            } catch (RuntimeException failure) {
                call.cancel();
                throw failure;
            } finally { control.active().compareAndSet(call, null); }
        });
    }
}
