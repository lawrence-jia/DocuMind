package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** L3 连接已有能力，不另写一套向量 SQL，也不在模型调用外包数据库事务。 */
@Service
public class RagRetrievalService {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RagRetrievalService.class);
    private static final double RERANK_DEGRADE_FLOOR = 0.30;
    private static final double RERANK_DEGRADE_FACTOR = 0.70;
    private static final int MAX_RERANK_CANDIDATES = 200;

    private final KnowledgeBaseCatalog catalog;
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final RagChatProperties properties;

    private final ConfiguredReranker reranker;

    private final RetrievalPatchService feedback;

    @Autowired
    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker,
            RetrievalPatchService feedback) {
        this.catalog = catalog;
        this.embeddings = embeddings;
        this.search = search;
        this.properties = properties;
        this.reranker = reranker;
        this.feedback = feedback;
    }

    public RagRetrievalService(
            KnowledgeBaseCatalog catalog,
            EmbeddingService embeddings,
            KnowledgeVectorSearchService search,
            RagChatProperties properties,
            ConfiguredReranker reranker) {
        this(catalog, embeddings, search, properties, reranker, null);
    }

    private record EmbeddingKey(String model, String question) {}

    private record WeightedChannel(List<RagEvidence> items, double weight) {}

    private record ScoredEvidence(RagEvidence evidence, double score, double tieBreaker) {}

    private List<ScoredEvidence> candidates(
            KnowledgeBaseCatalog.Scope scope,
            List<String> questions,
            int recallTopK,
            BooleanSupplier cancelled,
            Map<EmbeddingKey, float[]> queryVectors,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics) {
        var bestVector = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestKeyword = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestEntity = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (String question : questions) {
            checkCancelled(cancelled);
            if (scope.vectorEnabled()) {
                var key = new EmbeddingKey(scope.embeddingModel(), question);
                float[] vector =
                        queryVectors.computeIfAbsent(
                                key,
                                input -> {
                                    var values = embeddings.embed(input.question(), input.model());
                                    float[] result = new float[values.size()];
                                    for (int i = 0; i < values.size(); i++)
                                        result[i] = values.get(i);
                                    return result;
                                });
                checkCancelled(cancelled);
                for (var hit : search.search(scope.collectionName(), vector, recallTopK)) {
                    if (hit.distance() != null
                            && Double.isFinite(hit.distance())
                            && hit.distance() <= properties.getMaxDistance())
                        bestVector.merge(
                                hit.chunkId(), hit, (a, b) -> a.distance() <= b.distance() ? a : b);
                }
            }
            if (scope.keywordEnabled())
                for (var hit : search.searchKeywords(scope.collectionName(), question, recallTopK))
                    bestKeyword.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            for (var hit : search.searchEntities(scope.collectionName(), question, recallTopK))
                bestEntity.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
        }

        // WeKnora low-recall local keyword query expansion
        if (scope.keywordEnabled() && properties.isQueryExpansionEnabled()) {
            var recalled = new HashSet<String>(bestVector.keySet());
            recalled.addAll(bestKeyword.keySet());
            if (recalled.size() < recallTopK) {
                int expTopK = Math.min(200, Math.max(recallTopK * 2, properties.getTopK() * 2));
                var seenVariants = new HashSet<String>();
                for (String question : questions) {
                    for (String variant : WeKnoraQueryExpander.expand(question)) {
                        if (!seenVariants.add(variant.toLowerCase())) continue;
                        checkCancelled(cancelled);
                        for (var hit : search.searchKeywords(scope.collectionName(), variant, expTopK)) {
                            bestKeyword.merge(
                                    hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
                        }
                    }
                }
            }
        }

        var vectors =
                bestVector.values().stream()
                        .sorted(
                                Comparator.comparingDouble(
                                                KnowledgeVectorSearchService.Hit::distance)
                                        .thenComparing(KnowledgeVectorSearchService.Hit::chunkId))
                        .<RagEvidence>map(RagEvidence.Vector::new)
                        .toList();
        var channels =
                new ArrayList<>(
                        List.of(
                                new WeightedChannel(vectors, properties.getRrfVectorWeight()),
                                new WeightedChannel(
                                        byScore(bestKeyword), properties.getRrfKeywordWeight()),
                                new WeightedChannel(
                                        byScore(bestEntity), properties.getRrfKeywordWeight())));
        if (diagnostics != null) {
            diagnostics.record(scope.id() + "/vector", vectors);
            diagnostics.record(scope.id() + "/keyword", channels.get(1).items());
            diagnostics.record(scope.id() + "/entity", channels.get(2).items());
        }
        if (scope.keywordEnabled() && !kinds.isEmpty()) {
            var best = new LinkedHashMap<String, KnowledgeVectorSearchService.Hit>();
            for (String question : questions) {
                checkCancelled(cancelled);
                for (var hit : feedback.search(scope.id(), question, kinds, draft, recallTopK)) {
                    best.merge(slot(hit), hit, (a, b) -> a.score() >= b.score() ? a : b);
                }
            }
            var hits = byScore(best).stream().limit(recallTopK).toList();
            if (diagnostics != null) diagnostics.record(scope.id() + "/feedback", hits);
            var originals = new HashMap<>(bestEntity);
            originals.putAll(bestKeyword);
            originals.putAll(bestVector);
            var votes =
                    hits.stream()
                            .map(
                                    item -> {
                                        var hit = ((RagEvidence.Vector) item).hit();
                                        var original = originals.get(hit.chunkId());
                                        return original != null
                                                        && !"feedback_interval"
                                                                .equals(hit.sourceType())
                                                ? new RagEvidence.Vector(original)
                                                : item;
                                    })
                            .toList();
            channels.add(new WeightedChannel(votes, properties.getRrfKeywordWeight()));
        }
        if (scope.vectorEnabled() && kinds.contains(Kind.interval)) {
            var intervals = new LinkedHashMap<String, KnowledgeVectorSearchService.Hit>();
            for (String question : questions) {
                checkCancelled(cancelled);
                float[] vector =
                        queryVectors.get(new EmbeddingKey(scope.embeddingModel(), question));
                for (var hit :
                        feedback.searchIntervals(
                                scope.id(),
                                scope.embeddingModel(),
                                vector,
                                properties.getMaxDistance(),
                                draft,
                                recallTopK)) {
                    intervals.merge(slot(hit), hit, (a, b) -> a.score() >= b.score() ? a : b);
                }
            }
            var hits = byScore(intervals).stream().limit(recallTopK).toList();
            if (diagnostics != null) diagnostics.record(scope.id() + "/intervalVector", hits);
            channels.add(new WeightedChannel(hits, properties.getRrfVectorWeight()));
        }
        return fuseWeightedChannels(channels, 600);
    }

    private List<RagEvidence> byScore(Map<String, KnowledgeVectorSearchService.Hit> hits) {
        return hits.values().stream()
                .sorted(
                        Comparator.comparingDouble(
                                        (KnowledgeVectorSearchService.Hit hit) -> hit.score())
                                .reversed()
                                .thenComparing(KnowledgeVectorSearchService.Hit::chunkId))
                .<RagEvidence>map(RagEvidence.Vector::new)
                .toList();
    }

    private List<ScoredEvidence> rerankCandidates(
            List<String> questions,
            List<ScoredEvidence> candidates,
            int resultLimit,
            BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        if (candidates.isEmpty()) return List.of();
        int cap = Math.min(candidates.size(), Math.max(MAX_RERANK_CANDIDATES, resultLimit));
        List<ScoredEvidence> pool = candidates.subList(0, cap);

        List<ScoredEvidence> scored = pool;
        if (pool.size() >= 2) {
            try {
                var order =
                        reranker.rank(
                                String.join("\n", questions),
                                pool.stream().map(c -> rerankPassage(c.evidence())).toList());
                if (!order.isEmpty()) {
                    var valid =
                            order.stream()
                                    .filter(r -> r.index() >= 0 && r.index() < pool.size())
                                    .toList();
                    var passing = applyWeKnoraThreshold(valid);
                    if (passing.isEmpty()) {
                        return List.of();
                    }
                    var blended = new ArrayList<ScoredEvidence>(passing.size());
                    var seenIdx = new HashSet<Integer>();
                    for (var row : passing) {
                        if (!seenIdx.add(row.index())) continue;
                        var base = pool.get(row.index());
                        double composite = compositeScore(row.score(), base.score());
                        blended.add(new ScoredEvidence(base.evidence(), composite, row.score()));
                    }
                    blended.sort(
                            Comparator.comparingDouble(ScoredEvidence::score)
                                    .reversed()
                                    .thenComparing(
                                            Comparator.comparingDouble(ScoredEvidence::tieBreaker)
                                                    .reversed()));
                    scored = blended;
                }
            } catch (RuntimeException error) {
                log.warn("Rerank 未完成，使用 RRF 候选排序");
            }
        }
        checkCancelled(cancelled);
        // Keep enough ranked candidates before parent-slot collapse so sibling children don't starve Top-K.
        int preCollapseCap = Math.min(scored.size(), Math.max(resultLimit * 4, 20));
        return scored.subList(0, preCollapseCap);
    }

    /** WeKnora ModelPassage + fitPassages: prepend document title and trim overly long passages. */
    private String rerankPassage(RagEvidence evidence) {
        String content = evidence.content() == null ? "" : evidence.content().strip();
        String title = evidence.docName() == null ? "" : evidence.docName().strip();
        String passage =
                title.isEmpty() || content.startsWith(title) ? content : title + "\n" + content;
        int limit = properties.getRerankMaxPassageChars();
        if (limit > 0 && passage.codePointCount(0, passage.length()) > limit) {
            return passage.substring(0, passage.offsetByCodePoints(0, limit));
        }
        return passage;
    }

    private List<RagEvidence> selectFinalTopK(List<ScoredEvidence> collapsed, int resultLimit) {
        if (collapsed.isEmpty() || resultLimit <= 0) return List.of();
        List<ScoredEvidence> selected =
                properties.isMmrEnabled() && collapsed.size() > 1
                        ? WeKnoraMmrSelector.select(
                                collapsed,
                                ScoredEvidence::score,
                                item -> item.evidence().content(),
                                resultLimit,
                                properties.getMmrLambda())
                        : collapsed.stream().limit(resultLimit).toList();
        return selected.stream().map(ScoredEvidence::evidence).toList();
    }

    /** WeKnora 阈值过滤与阶梯降级：主阈值 -> 0.7x 降级（不低于 0.3）-> Top-1 兜底分（默认 0.15）。 */
    private List<ConfiguredReranker.Rank> applyWeKnoraThreshold(
            List<ConfiguredReranker.Rank> scores) {
        if (scores.isEmpty()) return List.of();
        double threshold = properties.getRerankThreshold();
        var passing = filterByThreshold(scores, threshold);
        if (!passing.isEmpty()) return passing;
        if (threshold > RERANK_DEGRADE_FLOOR) {
            double degraded = Math.max(threshold * RERANK_DEGRADE_FACTOR, RERANK_DEGRADE_FLOOR);
            passing = filterByThreshold(scores, degraded);
            if (!passing.isEmpty()) return passing;
        }
        ConfiguredReranker.Rank best = scores.get(0);
        for (int i = 1; i < scores.size(); i++) {
            if (scores.get(i).score() > best.score()) best = scores.get(i);
        }
        return best.score() >= properties.getRerankFallbackMinScore() ? List.of(best) : List.of();
    }

    private List<ConfiguredReranker.Rank> filterByThreshold(
            List<ConfiguredReranker.Rank> scores, double threshold) {
        var out = new ArrayList<ConfiguredReranker.Rank>();
        for (var row : scores) {
            if (row.score() >= threshold) out.add(row);
        }
        return out;
    }

    /** WeKnora CompositeScore: clamp(0.6 * modelScore + 0.3 * baseScore + 0.1 * 1.0, 0, 1). */
    private static double compositeScore(double modelScore, double baseScore) {
        double composite = 0.6 * modelScore + 0.3 * baseScore + 0.1;
        return Math.min(1.0, Math.max(0.0, composite));
    }

    public record Target(String kbId, List<String> questions, int topK) {}

    public List<RagEvidence> retrieveRouted(
            List<Target> targets, BooleanSupplier cancelled) {
        return retrieveRouted(targets, cancelled, properties.getFeedbackKinds(), null, null);
    }

    public List<RagEvidence> retrieveRouted(
            List<Target> targets,
            BooleanSupplier cancelled,
            List<Kind> kinds,
            String draft,
            RetrievalDiagnostics diagnostics) {
        if (targets.isEmpty() || targets.size() > 6) throw new ClientException("检索范围不合法");
        var scopes = new LinkedHashMap<String, KnowledgeBaseCatalog.Scope>();
        for (var target : targets) {
            if (target.questions().isEmpty()
                    || target.questions().size() > properties.getMaxSearchQuestions())
                throw new ClientException("检索问题数量不合法");
            target.questions().forEach(this::validateQuestion);
            scopes.computeIfAbsent(target.kbId(), catalog::requireReady);
        }
        var queryVectors = new HashMap<EmbeddingKey, float[]>();
        var questions = new LinkedHashSet<String>();
        var channels = new ArrayList<List<RagEvidence>>();
        List<ScoredEvidence> singleKbResult = List.of();
        int resultLimit = properties.getTopK();
        for (var target : targets) {
            questions.addAll(target.questions());
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            if (targets.size() == 1) resultLimit = limit;
            int recallDepth = Math.min(200, Math.max(limit, properties.getEmbeddingTopK()));
            var perKb =
                    candidates(
                            scopes.get(target.kbId()),
                            target.questions(),
                            recallDepth,
                            cancelled,
                            queryVectors,
                            kinds,
                            draft,
                            diagnostics);
            if (targets.size() == 1) {
                singleKbResult = perKb;
            } else {
                channels.add(perKb.stream().map(ScoredEvidence::evidence).toList());
            }
        }
        var fused = targets.size() == 1 ? singleKbResult : fuseChannels(channels, 600);
        if (diagnostics != null) fused = fused.subList(0, diagnostics.admitted(fused.size()));
        var reranked = rerankCandidates(List.copyOf(questions), fused, resultLimit, cancelled);
        var collapsed = expandAndCollapseParentSlots(scopes, reranked, cancelled, draft);
        if (diagnostics != null) {
            diagnostics.record("fused", fused.stream().map(ScoredEvidence::evidence).toList());
            diagnostics.record(
                    "reranked", reranked.stream().map(ScoredEvidence::evidence).toList());
            diagnostics.record(
                    "collapsed", collapsed.stream().map(ScoredEvidence::evidence).toList());
        }
        var selected =
                selectFinalTopK(collapsed, resultLimit).stream()
                        .filter(item -> item.content() != null && !item.content().isBlank())
                        .toList();
        if (diagnostics != null) {
            diagnostics.record("selected", selected);
            try {
                diagnostics.resolve(feedback);
            } catch (RuntimeException error) {
                log.warn("无法读取诊断来源位置", error);
            }
        }
        return selected;
    }

    /**
     * WeKnora ParentSlotAggregation: resolve parent/context chunks and collapse sibling slots
     * before Top-K.
     */
    private List<ScoredEvidence> expandAndCollapseParentSlots(
            Map<String, KnowledgeBaseCatalog.Scope> scopes,
            List<ScoredEvidence> ranked,
            BooleanSupplier cancelled,
            String draft) {
        if (ranked.isEmpty()) return List.of();
        var seedsByKb = new LinkedHashMap<String, List<KnowledgeVectorSearchService.Hit>>();
        var patchesByKb = new HashMap<String, Set<String>>();
        for (var item : ranked) {
            if (item.evidence() instanceof RagEvidence.Vector vector) {
                if (isFeedback(vector.hit())) {
                    patchesByKb
                            .computeIfAbsent(vector.kbId(), id -> new HashSet<>())
                            .add(patchId(vector.hit()));
                } else {
                    seedsByKb
                            .computeIfAbsent(vector.kbId(), id -> new ArrayList<>())
                            .add(vector.hit());
                }
            }
        }
        var currentPatches = new HashSet<String>();
        patchesByKb.forEach((kb, ids) -> currentPatches.addAll(feedback.validIds(kb, ids, draft)));

        var expandedBySeed = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (var entry : seedsByKb.entrySet()) {
            checkCancelled(cancelled);
            String collection = scopes.get(entry.getKey()).collectionName();
            for (var hit : search.expand(collection, entry.getValue()))
                for (String id : hit.matchedChunkIds()) expandedBySeed.put(id, hit);
        }

        // Collapse hits that resolve to the same parent/canonical chunkId, keeping the highest score.
        var bySlot = new LinkedHashMap<String, ScoredEvidence>();
        for (var item : ranked) {
            if (item.evidence() instanceof RagEvidence.Vector seed) {
                if (isFeedback(seed.hit()) && !currentPatches.contains(patchId(seed.hit())))
                    continue;
                var hit =
                        isFeedback(seed.hit())
                                ? seed.hit()
                                : expandedBySeed.get(seed.hit().chunkId());
                if (hit == null || hit.content() == null || hit.content().isBlank()) continue;
                String slotKey = slot(hit);
                bySlot.merge(
                        slotKey,
                        new ScoredEvidence(new RagEvidence.Vector(hit), item.score(), item.tieBreaker()),
                        (existing, incoming) ->
                                incoming.score() > existing.score() ? incoming : existing);
            } else {
                bySlot.putIfAbsent("raw:" + System.identityHashCode(item), item);
            }
        }
        return List.copyOf(bySlot.values());
    }

    private static String patchId(KnowledgeVectorSearchService.Hit hit) {
        var locators = hit.sourceLocators();
        return (String) locators.get(locators.size() - 1).get("patchId");
    }

    private static boolean isFeedback(KnowledgeVectorSearchService.Hit hit) {
        return hit.sourceType() != null && hit.sourceType().startsWith("feedback_");
    }

    private static String slot(KnowledgeVectorSearchService.Hit hit) {
        String key = hit.kbId() + ":" + hit.chunkId();
        if ("feedback_interval".equals(hit.sourceType())) {
            return key + ":" + hit.contextChunkIds() + ":" + hit.content();
        }
        return key;
    }

    private void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("任务已结束");
    }

    /** RRF 合并通道名次，保留归一化检索分（[0, 1]）。 */
    private List<ScoredEvidence> fuseChannels(List<List<RagEvidence>> channels, int topK) {
        return fuseWeightedChannels(
                channels.stream().map(c -> new WeightedChannel(c, 1.0)).toList(), topK);
    }

    /** WeKnora 加权 RRF：score += weight / (rrfK + rank)，并归一化到 [0, 1] 供 CompositeScore 融合。 */
    private List<ScoredEvidence> fuseWeightedChannels(List<WeightedChannel> channels, int topK) {
        int rrfK = Math.max(1, properties.getRrfK());
        var candidates = new LinkedHashMap<EvidenceKey, RagEvidence>();
        var scores = new HashMap<EvidenceKey, Double>();
        for (var channel : channels) {
            if (channel.weight() <= 0.0) continue;
            var seen = new HashSet<EvidenceKey>();
            var items = channel.items();
            for (int i = 0; i < items.size(); i++) {
                var item = items.get(i);
                var key = EvidenceKey.of(item);
                if (!seen.add(key)) continue; // 同一路的重复正文不能额外投票。
                // 仅同库同文档且正文完全一致才合并；先放向量，保留真实业务块及原 distance。
                candidates.putIfAbsent(key, item);
                scores.merge(key, channel.weight() / (rrfK + i + 1), Double::sum);
            }
        }
        var ranked = new ArrayList<>(candidates.entrySet());
        // List.sort 稳定，等分沿用通道及原名次的确定顺序。
        ranked.sort(
                Comparator.comparingDouble(
                                (Map.Entry<EvidenceKey, RagEvidence> entry) ->
                                        scores.get(entry.getKey()))
                        .reversed());
        double maxScore = ranked.isEmpty() ? 0.0 : scores.getOrDefault(ranked.get(0).getKey(), 0.0);
        return ranked.stream()
                .limit(topK)
                .map(
                        entry -> {
                            double raw = scores.getOrDefault(entry.getKey(), 0.0);
                            double normalized = maxScore > 0.0 ? raw / maxScore : 0.0;
                            return new ScoredEvidence(entry.getValue(), normalized, raw);
                        })
                .toList();
    }

    private void validateQuestion(String question) {
        if (question == null
                || question.isBlank()
                || question.codePointCount(0, question.length()) > 2000)
            throw new ClientException("问题不能为空且不能超过 2000 字符");
    }

    private record EvidenceKey(String kbId, String docId, String content) {
        static EvidenceKey of(RagEvidence item) {
            return new EvidenceKey(
                    item.kbId(),
                    item.docId(),
                    item instanceof RagEvidence.Vector v
                                    && "feedback_interval".equals(v.hit().sourceType())
                            ? slot(v.hit())
                            : item.content());
        }
    }
}
