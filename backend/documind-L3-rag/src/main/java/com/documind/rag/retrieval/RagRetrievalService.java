package com.documind.rag.retrieval;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.rag.config.RagChatProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** L3 连接已有能力，不另写一套向量 SQL，也不在模型调用外包数据库事务。 */
@Service
public class RagRetrievalService {
    private static final int RRF_K = 60;
    private final KnowledgeBaseCatalog catalog;
    private final EmbeddingService embeddings;
    private final KnowledgeVectorSearchService search;
    private final RagChatProperties properties;
    private final Optional<GraphSearchChannel> graph;

    /** 保留已有测试、嵌入式调用者的四参构造，默认只走向量。 */
    public RagRetrievalService(KnowledgeBaseCatalog catalog, EmbeddingService embeddings,
                               KnowledgeVectorSearchService search, RagChatProperties properties) {
        this(catalog, embeddings, search, properties, Optional.empty());
    }

    @Autowired
    public RagRetrievalService(KnowledgeBaseCatalog catalog, EmbeddingService embeddings,
                               KnowledgeVectorSearchService search, RagChatProperties properties,
                               Optional<GraphSearchChannel> graph) {
        this.catalog = catalog;
        this.embeddings = embeddings;
        this.search = search;
        this.properties = properties;
        this.graph = graph;
    }

    public RagRetrievalResult retrieveMany(String kbId, List<String> questions) {
        if (questions == null || questions.isEmpty() || questions.size() > properties.getMaxSearchQuestions())
            throw new ClientException("检索问题数量不合法");
        questions.forEach(this::validateQuestion);
        return retrieve(catalog.requireReady(kbId), questions);
    }

    public RagRetrievalResult retrieve(String kbId, String question) {
        validateQuestion(question);
        return retrieve(catalog.requireReady(kbId), List.of(question));
    }

    private RagRetrievalResult retrieve(KnowledgeBaseCatalog.Scope scope, List<String> questions) {
        return retrieve(scope, questions, properties.getTopK(), () -> false);
    }

    private RagRetrievalResult retrieve(KnowledgeBaseCatalog.Scope scope, List<String> questions, int topK, java.util.function.BooleanSupplier cancelled) {
        var bestVector = new HashMap<String, KnowledgeVectorSearchService.Hit>();
        var bestGraph = new HashMap<EvidenceKey, RagEvidence.Graph>();
        for (String question : questions) {
            if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("任务已结束");
            // 查询向量必须使用该知识库入库时的模型，不能擅自使用全局默认模型。
            var values = embeddings.embed(question, scope.embeddingModel());
            float[] vector = new float[values.size()];
            for (int i = 0; i < values.size(); i++) vector[i] = values.get(i);
            // L2 在 SQL LIMIT 前排除禁用/删除/错误归属的数据，L3 仅增加相关性阈值。
            for (var hit : search.search(scope.collectionName(), vector, topK)) {
                if (Double.isFinite(hit.distance()) && hit.distance() <= properties.getMaxDistance())
                    bestVector.merge(hit.chunkId(), hit, (a, b) -> a.distance() <= b.distance() ? a : b);
            }
            // 图谱通道自己处理开关、超时降级和文档来源校验；向量错误仍然正常向上抛出。
            if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("任务已结束");
            for (var hit : graph.map(channel -> channel.search(scope, question)).orElseGet(List::of))
                bestGraph.merge(EvidenceKey.of(hit), hit, (a, b) -> a.score() >= b.score() ? a : b);
        }
        // 多问题先在各通道取最佳原始分再融合，不能每个问题先截断融合池而丢失候选。
        var vectors = bestVector.values().stream()
                .sorted(Comparator.comparingDouble(KnowledgeVectorSearchService.Hit::distance)
                        .thenComparing(KnowledgeVectorSearchService.Hit::chunkId))
                .<RagEvidence>map(RagEvidence.Vector::new).toList();
        var graphs = bestGraph.values().stream()
                .sorted(Comparator.comparingDouble(RagEvidence.Graph::score).reversed()
                        .thenComparing(RagEvidence.Graph::evidenceId))
                .<RagEvidence>map(item -> item).toList();
        return RagRetrievalResult.fromEvidence(scope, fuse(vectors, graphs, topK));
    }

    public record Target(String kbId, List<String> questions, int topK) { }

    public RagRetrievalResult retrieveRouted(List<Target> targets, java.util.function.BooleanSupplier cancelled) {
        if (targets.isEmpty() || targets.size() > 6) throw new ClientException("检索范围不合法");
        var candidates = new LinkedHashMap<EvidenceKey,RagEvidence>();
        var scores = new HashMap<EvidenceKey,Double>();
        KnowledgeBaseCatalog.Scope first = null;
        for (var target : targets) {
            if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("任务已结束");
            if (target.questions().isEmpty() || target.questions().size() > properties.getMaxSearchQuestions()) throw new ClientException("检索问题数量不合法");
            target.questions().forEach(this::validateQuestion);
            var scope = catalog.requireReady(target.kbId());
            if (first == null) first = scope;
            int limit = target.topK() <= 0 ? properties.getTopK() : Math.min(100, target.topK());
            var result = retrieve(scope, target.questions(), limit, cancelled);
            if (targets.size() == 1) return result;
            for (int i=0; i<result.evidence().size(); i++) {
                var item = result.evidence().get(i); var key = EvidenceKey.of(item);
                candidates.putIfAbsent(key,item); scores.merge(key,1.0/(RRF_K+i+1),Double::sum);
            }
        }
        var ranked = new ArrayList<>(candidates.keySet());
        ranked.sort(Comparator.comparingDouble((EvidenceKey key) -> scores.get(key)).reversed());
        return RagRetrievalResult.fromEvidence(first, ranked.stream().limit(properties.getTopK()).map(candidates::get).toList());
    }

    /** 最小两路 RRF：只比较名次，不以图谱 1/rank 伪造余弦 distance，也不覆盖通道原分。 */
    private List<RagEvidence> fuse(List<RagEvidence> vectors, List<RagEvidence> graphs, int topK) {
        var vectorContent = withContent(vectors);
        var graphContent = withContent(graphs);
        if (graphContent.isEmpty()) return vectorContent.stream().limit(topK).toList();
        if (vectorContent.isEmpty()) return graphContent.stream().limit(topK).toList();

        var candidates = new LinkedHashMap<EvidenceKey, RagEvidence>();
        var scores = new HashMap<EvidenceKey, Double>();
        for (var channel : List.of(vectorContent, graphContent)) {
            var seen = new HashSet<EvidenceKey>();
            for (int i = 0; i < channel.size(); i++) {
                var item = channel.get(i);
                var key = EvidenceKey.of(item);
                if (!seen.add(key)) continue; // 同一路的重复正文不能额外投票。
                // 仅同库同文档且正文完全一致才合并；先放向量，保留真实业务块及原 distance。
                candidates.putIfAbsent(key, item);
                scores.merge(key, 1.0 / (RRF_K + i + 1), Double::sum);
            }
        }
        var ranked = new ArrayList<>(candidates.entrySet());
        // List.sort 稳定，等分沿用通道及原名次的确定顺序。
        ranked.sort(Comparator.comparingDouble((Map.Entry<EvidenceKey, RagEvidence> entry) -> scores.get(entry.getKey())).reversed());
        return ranked.stream().limit(topK).map(Map.Entry::getValue).toList();
    }

    private List<RagEvidence> withContent(List<RagEvidence> items) {
        return items.stream().filter(item -> item.content() != null && !item.content().isBlank()).toList();
    }

    private void validateQuestion(String question) {
        if (question == null || question.isBlank() || question.codePointCount(0, question.length()) > 2000)
            throw new ClientException("问题不能为空且不能超过 2000 字符");
    }

    private record EvidenceKey(String kbId, String docId, String content) {
        static EvidenceKey of(RagEvidence item) { return new EvidenceKey(item.kbId(), item.docId(), item.content()); }
    }
}
