package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** L3 连接已有能力，不另写一套向量 SQL，也不在模型调用外包数据库事务。 */
@Service
@RequiredArgsConstructor
public class RagRetrievalService {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RagRetrievalService.class);
    private final KnowledgeBaseCatalog catalog;
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final RagChatProperties properties;

    private final ConfiguredReranker reranker;

    private record EmbeddingKey(String model, String question) {}

    private record WeightedChannel(List<RagEvidence> items, double weight) {}

    private List<RagEvidence> candidates(
            KnowledgeBaseCatalog.Scope scope,
            List<String> questions,
            int topK,
            BooleanSupplier cancelled,
            Map<EmbeddingKey, float[]> queryVectors) {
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
                for (var hit : search.search(scope.collectionName(), vector, topK)) {
                    if (hit.distance() != null
                            && Double.isFinite(hit.distance())
                            && hit.distance() <= properties.getMaxDistance())
                        bestVector.merge(
                                hit.chunkId(), hit, (a, b) -> a.distance() <= b.distance() ? a : b);
                }
            }
            if (scope.keywordEnabled())
                for (var hit : search.searchKeywords(scope.collectionName(), question, topK))
                    bestKeyword.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            for (var hit : search.searchEntities(scope.collectionName(), question, topK))
                bestEntity.merge(hit.chunkId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
        }

        // WeKnora low-recall local keyword query expansion
        if (scope.keywordEnabled() && properties.isQueryExpansionEnabled()) {
            var recalled = new HashSet<String>(bestVector.keySet());
            recalled.addAll(bestKeyword.keySet());
            if (recalled.size() < topK) {
                int expTopK = Math.min(200, Math.max(topK * 2, properties.getTopK() * 2));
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
        return fuseWeightedChannels(
                List.of(
                        new WeightedChannel(vectors, properties.getRrfVectorWeight()),
                        new WeightedChannel(byScore(bestKeyword), properties.getRrfKeywordWeight()),
                        new WeightedChannel(byScore(bestEntity), properties.getRrfKeywordWeight())),
                600);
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

    private List<RagEvidence> rerank(
            List<String> questions,
            List<RagEvidence> candidates,
            BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        if (candidates.size() < 2) return candidates;
        List<RagEvidence> ranked = candidates;
        try {
            var order = reranker.rank(String.join("\n", questions),
                    candidates.stream().map(RagEvidence::content).toList());
            if (!order.isEmpty()) {
                var indices = new LinkedHashSet<Integer>();
                for (var row : order) indices.add(row.index());
                for (int i = 0; i < candidates.size(); i++) indices.add(i);
                ranked = indices.stream().map(candidates::get).toList();
            }
        } catch (RuntimeException error) {
            log.warn("Rerank 未完成，使用 RRF 候选排序");
        }
        checkCancelled(cancelled);
        return ranked;
    }

    public record Target(String kbId, List<String> questions, int topK) {}

    public List<RagEvidence> retrieveRouted(
            List<Target> targets, BooleanSupplier cancelled) {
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
        int resultLimit = properties.getTopK();
        for (var target : targets) {
            questions.addAll(target.questions());
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            if (targets.size() == 1) resultLimit = limit;
            channels.add(candidates(scopes.get(target.kbId()), target.questions(),
                    limit, cancelled, queryVectors));
        }
        var ranked = rerank(List.copyOf(questions), fuseChannels(channels, 600), cancelled);
        var finalists = ranked.stream().limit(resultLimit).toList();
        return expand(scopes, finalists, cancelled).stream()
                .filter(item -> item.content() != null && !item.content().isBlank()).toList();
    }

    private List<RagEvidence> expand(
            Map<String, KnowledgeBaseCatalog.Scope> scopes, List<RagEvidence> finalists,
            BooleanSupplier cancelled) {
        var seedsByKb = new LinkedHashMap<String, List<KnowledgeVectorSearchService.Hit>>();
        for (var item : finalists)
            if (item instanceof RagEvidence.Vector vector)
                seedsByKb.computeIfAbsent(item.kbId(), id -> new ArrayList<>()).add(vector.hit());

        var expandedBySeed = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        for (var entry : seedsByKb.entrySet()) {
            checkCancelled(cancelled);
            String collection = scopes.get(entry.getKey()).collectionName();
            for (var hit : search.expand(collection, entry.getValue()))
                for (String id : hit.matchedChunkIds()) expandedBySeed.put(id, hit);
        }

        var output = new ArrayList<RagEvidence>();
        var emitted = new HashSet<String>();
        for (var item : finalists) {
            if (item instanceof RagEvidence.Vector seed) {
                var hit = expandedBySeed.get(seed.hit().chunkId());
                if (hit != null && emitted.add(hit.chunkId())) output.add(new RagEvidence.Vector(hit));
            } else {
                output.add(item);
            }
        }
        return output;
    }

    private void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("任务已结束");
    }

    /** RRF 合并通道名次，保留原始分数。 */
    private List<RagEvidence> fuseChannels(List<List<RagEvidence>> channels, int topK) {
        return fuseWeightedChannels(
                channels.stream().map(c -> new WeightedChannel(c, 1.0)).toList(), topK);
    }

    /** WeKnora 加权 RRF：score += weight / (rrfK + rank)。 */
    private List<RagEvidence> fuseWeightedChannels(List<WeightedChannel> channels, int topK) {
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
        return ranked.stream().limit(topK).map(Map.Entry::getValue).toList();
    }

    private void validateQuestion(String question) {
        if (question == null
                || question.isBlank()
                || question.codePointCount(0, question.length()) > 2000)
            throw new ClientException("问题不能为空且不能超过 2000 字符");
    }

    private record EvidenceKey(String kbId, String docId, String content) {
        static EvidenceKey of(RagEvidence item) {
            return new EvidenceKey(item.kbId(), item.docId(), item.content());
        }
    }
}
