package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.kb.service.impl.Sag2LexicalTokenizer;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.service.QueryRewriteService;
import com.documind.repository.chat.*;
import com.documind.repository.rerank.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.documind.rag.retrieval.AdaptiveRecall.key;
import static com.documind.repository.rerank.JevTaskType.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdaptiveRag {
    private final AdaptiveRecall recall;
    private final QueryRewriteService rewrite;
    private final JevDecisionClient jev;
    private final MinimalAgentOrchestrator agent;
    private final ResourceLimiter limits;
    private final RagChatProperties config;

    public record Result(String query, List<RagEvidence> evidence, List<Map<String,Object>> rounds) {}

    public String preprocess(String question, List<ChatMessage> history, String model, Function<ChatRequest,String> invoke) {
        if (history.isEmpty() || !config.isQueryRewriteEnabled()) return question;
        var turns = history.stream().map(m -> m.role() + " " + m.content()).toList();
        if (Boolean.FALSE.equals(decide(CONTEXT_DEPENDENCY, question, turns))) return question;
        return rewrite.standalone(question, history, model, invoke);
    }

    private Boolean decide(JevTaskType task, String question, List<String> context) {
        try { return jev.decide(task, question, context); }
        catch (CancellationException e) { throw e; }
        catch (RuntimeException e) {
            log.warn("JEV {} unavailable: {}", task, e.getClass().getSimpleName());
            return null;
        }
    }

    public Result run(String query, List<String> ids, String model, Function<ChatRequest,String> invoke,
                      BooleanSupplier cancelled, long deadline) {
        return new Run(query, ids, cancelled, deadline).retrieve(model, invoke);
    }

    private final class Run {
        final String query;
        final List<String> ids;
        final BooleanSupplier cancelled;
        final long deadline;
        final AdaptiveRecall.Session session;
        final List<Map<String,Object>> trace = new ArrayList<>();
        final Set<String> tried = new LinkedHashSet<>();
        final Set<String> seen = new HashSet<>();
        final Map<String,Double> relevance = new HashMap<>();
        List<Hit> evidence = List.of();
        Map<String,Object> round;
        final Map<List<String>, Boolean> assessed = new HashMap<>();

        Run(String query, List<String> ids, BooleanSupplier cancelled, long deadline) {
            this.query = query;
            this.ids = ids;
            this.cancelled = cancelled;
            this.deadline = deadline;
            session = recall.new Session(ids, cancelled);
            tried.add(query);
        }

        void check() {
            if (cancelled.getAsBoolean() || System.currentTimeMillis() >= deadline) throw new CancellationException();
        }

        Result retrieve(String model, Function<ChatRequest,String> invoke) {
            start(0);
            var first = session.recall(List.of(query), 10, false);
            recordChannels(first);
            var top = first.hits().stream().limit(10).toList();
            first.scores().forEach((k,v) -> relevance.put(k, v * (config.getRrfK()+1) / 2));
            if (assess(top, first)) return finish();
            if (!jev.isEnabled()) return new Result(query, List.of(), trace);
            int stale = 0;
            for (int level = 1; level <= 3 && stale < 2; level++) {
                check();
                var budget = RefinementPolicy.snapshot(limits, level);
                if (level > budget.level()) {
                    round.put("stop", "LOAD_LIMIT");
                    break;
                }
                int before = seen.size();
                start(level);
                List<Hit> next;
                if (level == 1) {
                    var expanded = session.recall(List.of(query), 30, true);
                    recordChannels(expanded);
                    next = rank(expanded.hits(), List.of(), query);
                } else if (level == 2) {
                    var queries = rewrite.fillGaps(query, snippets(query, evidence, 480), model, invoke).stream()
                            .filter(q -> !tried.contains(q)).limit(budget.queries()).toList();
                    if (queries.isEmpty()) { round.put("stop", "NO_NEW_QUERIES"); stale++; continue; }
                    next = supplement(queries);
                } else {
                    if (!config.isMinimalAgentEnabled()) { round.put("stop", "AGENT_DISABLED"); break; }
                    var result = agent.refine(query, ids, asEvidence(evidence), List.copyOf(tried), cancelled, invoke,
                            Math.min(budget.steps(), config.getMinimalAgentMaxSteps()), queries -> {
                                check();
                                if (RefinementPolicy.snapshot(limits, 3).level() < 3) return List.of();
                                var hits = supplement(queries);
                                evidence = merge(hits, evidence);
                                return asEvidence(hits);
                            });
                    round.put("agentSteps", result.steps());
                    next = result.evidence().stream().map(e -> ((RagEvidence.Vector)e).hit()).toList();
                }
                if (assess(level == 1 ? next : merge(next, evidence), null)) return finish();
                stale = seen.size() == before ? stale + 1 : 0;
            }
            return new Result(query, List.of(), trace);
        }

        List<Hit> supplement(List<String> queries) {
            tried.addAll(queries);
            var batch = session.recall(queries, 10, false);
            recordChannels(batch);
            var existing = evidence.stream().map(AdaptiveRecall::key).collect(Collectors.toSet());
            var fresh = batch.hits().stream().filter(h -> !existing.contains(key(h))).toList();
            return rank(fresh, evidence, query + "\n待补充的检索线索：" + String.join("；", queries));
        }

        List<Hit> rank(List<Hit> hits, List<Hit> prior, String question) {
            check();
            var pool = hits.stream().limit(30).toList();
            round.put("ranking", "RRF");
            if (pool.size() < 2 || !jev.isEnabled() || limits.jev.pressure() >= .85) {
                round.put("fallback", pool.size() < 2 ? "SINGLE_OR_EMPTY" : "JEV_UNAVAILABLE_OR_BUSY");
                return pool;
            }
            var candidates = pool.stream().map(h -> new JevDecisionClient.Candidate(h.docName(),h.content())).toList();
            var context = prior.stream().map(h -> new JevDecisionClient.Evidence(h.docName(), h.content(), null)).toList();
            try {
                var ranks = jev.scoreWithContext(question, candidates, context);
                var ordered = new LinkedHashSet<Hit>();
                for (var r : ranks) {
                    var h = pool.get(r.index());
                    relevance.put(key(h), r.score());
                    ordered.add(h);
                }
                if (!ordered.isEmpty()) round.put("ranking", "JEV");
                round.put("scored", ordered.size());
                ordered.addAll(pool);
                return List.copyOf(ordered);
            } catch (CancellationException e) { throw e; }
            catch (RuntimeException e) {
                round.put("fallback", e.getClass().getSimpleName());
                return pool;
            }
        }

        boolean assess(List<Hit> candidates, AdaptiveRecall.Batch first) {
            check();
            var window = candidates.stream().limit(10).toList();
            // Drop a low-scoring tail only before the gate checks the reduced evidence set.
            if ("JEV".equals(round.get("ranking")) && !window.isEmpty()) {
                double floor = relevance.getOrDefault(key(window.get(0)), 0.0) * config.getRerankCliffRatio();
                var terms = Sag2LexicalTokenizer.tokenizeQuery(query);
                for (int i = 1; i < window.size(); i++) {
                    if (relevance.getOrDefault(key(window.get(i)), 1.0) >= floor) continue;
                    var prefix = window.subList(0, i);
                    var text = prefix.stream().map(Hit::content).collect(Collectors.joining("\n")).toLowerCase(Locale.ROOT);
                    if (!terms.isEmpty() && terms.stream().allMatch(text::contains)) window = prefix;
                    break;
                }
            }
            evidence = session.current(window, false);
            evidence.forEach(h -> seen.add(key(h)));
            round.put("candidates", evidence.size());
            if (evidence.isEmpty()) { round.put("quality", "EMPTY"); return false; }
            var terms = Sag2LexicalTokenizer.tokenizeQuery(query);
            var text = evidence.stream().map(Hit::content).collect(Collectors.joining("\n")).toLowerCase(Locale.ROOT);
            double coverage = terms.isEmpty() ? 0 : terms.stream().filter(text::contains).count() / (double)terms.size();
            round.put("coverage", coverage);
            if (first != null && fast(first, coverage)) {
                round.put("quality", "STATISTICAL_PASS");
                return true;
            }
            var passages = snippets(query, evidence, 1800);
            Boolean enough = assessed.computeIfAbsent(passages, texts -> decide(EVIDENCE_SUFFICIENCY, query, texts));
            round.put("quality", enough == null ? "JEV_UNAVAILABLE" : enough ? "SUFFICIENT" : "INSUFFICIENT");
            return Boolean.TRUE.equals(enough);
        }

        boolean fast(AdaptiveRecall.Batch batch, double coverage) {
            var dense = new HashSet<String>();
            var sparse = new HashSet<String>();
            for (var channel : batch.channels()) {
                var keys = channel.name().equals("vector") ? dense : sparse;
                channel.hits().stream().limit(5).map(AdaptiveRecall::key).forEach(keys::add);
            }
            dense.retainAll(sparse);
            double agreement = dense.size() / (5.0 * ids.size());
            double similarity = evidence.stream().map(Hit::distance).filter(Objects::nonNull)
                    .mapToDouble(d -> 1-d).max().orElse(-1);
            round.put("agreement", agreement);
            round.put("similarity", similarity);
            return config.getFastSimilarity() != null && config.getFastAgreement() != null && config.getFastCoverage() != null && coverage > 0 && similarity > -1 && agreement > 0
                    && similarity >= config.getFastSimilarity() && coverage >= config.getFastCoverage()
                    && agreement >= config.getFastAgreement() && batch.channels().stream().noneMatch(AdaptiveRecall.Channel::failed)
                    && !query.matches("(?is).*(对比|区别|分别|总结|以及|和|比较|compare|difference| and |[；;]).*");
        }

        Result finish() {
            check();
            var ordered = WeKnoraMmrSelector.select(evidence, h -> relevance.getOrDefault(key(h), .5),
                    Hit::content, evidence.size(), config.getMmrLambda());
            var expanded = session.current(ordered, true);
            var kept = expanded.stream().flatMap(h -> h.matchedChunkIds().stream().map(id -> h.kbId()+":"+id))
                    .collect(Collectors.toSet());
            if (ordered.stream().anyMatch(h -> !kept.contains(key(h)))) {
                round.put("quality", "SOURCE_CHANGED");
                return new Result(query, List.of(), trace);
            }
            return new Result(query, asEvidence(expanded), trace);
        }

        void start(int level) {
            round = new LinkedHashMap<>();
            round.put("level",level);
            trace.add(round);
        }

        void recordChannels(AdaptiveRecall.Batch batch) {
            round.put("channels",batch.channels().stream().map(c -> Map.of("name",c.name(),"hits",c.hits().size(),
                    "ms",c.millis(),"failed",c.failed())).toList());
        }
    }

    private static List<String> snippets(String query, List<Hit> hits, int size) {
        return hits.stream().map(h -> h.docName() + "\n" + RagPromptBuilder.extractRelevantSnippet(query,h.content(),size)).toList();
    }

    private static List<RagEvidence> asEvidence(List<Hit> hits) {
        return hits.stream().<RagEvidence>map(RagEvidence.Vector::new).toList();
    }

    // Reserve slots for earlier bridge facts when new candidates arrive.
    private static List<Hit> merge(List<Hit> fresh, List<Hit> prior) {
        var union = new LinkedHashMap<String,Hit>();
        for (int i=0; i<10; i++) {
            if (i<fresh.size()) union.putIfAbsent(key(fresh.get(i)), fresh.get(i));
            if (i<prior.size()) union.putIfAbsent(key(prior.get(i)), prior.get(i));
        }
        return union.values().stream().limit(10).toList();
    }
}
