package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeDocumentSourceService;
import com.documind.repository.graph.LightRagClient;
import com.documind.repository.graph.config.GraphProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** LightRAG 只召回正文；单库问答不接纳 unmatched，也不把路径、全图回答或引用 ID 当业务块。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "rag.graph", name = "type", havingValue = "lightrag")
public class GraphSearchChannel {
    private final LightRagClient client;
    private final GraphProperties properties;
    private final KnowledgeDocumentSourceService documents;

    public List<RagEvidence.Graph> search(KnowledgeBaseCatalog.Scope scope, String question) {
        if (!properties.isRetrievalEnabled() || scope.collectionName() == null || scope.collectionName().isBlank())
            return List.of();
        try {
            // L1 的 /query 请求用 retrievalTimeoutMs 约束完整 HTTP 调用，不额外创建无界后台任务。
            var result = client.retrieveByScope(question, properties.getLightrag().getQueryMode(),
                    properties.getRetrievalTopK(), List.of(scope.collectionName()));
            var candidates = result.matched().stream()
                    .filter(chunk -> scope.collectionName().equals(chunk.collectionName()))
                    .filter(chunk -> chunk.docId() != null && !chunk.docId().isBlank())
                    .filter(chunk -> chunk.text() != null && !chunk.text().isBlank() && Double.isFinite(chunk.score()))
                    .toList();
            if (candidates.isEmpty()) return List.of();
            var sources = documents.findEligible(scope.id(), scope.collectionName(),
                    candidates.stream().map(chunk -> chunk.docId()).distinct().toList());
            return candidates.stream().filter(chunk -> sources.containsKey(chunk.docId()))
                    .map(chunk -> {
                        var source = sources.get(chunk.docId());
                        return new RagEvidence.Graph(evidenceId(scope.id(), chunk.docId(), chunk.text()),
                                source.kbId(), source.docId(), chunk.text(), chunk.score(), source.docName(), source.fileType());
                    }).toList();
        } catch (RuntimeException failure) {
            // 含文档富化失败：无法验证归属时宁可丢弃整路图谱，向量主链路仍可回答。
            log.warn("Graph retrieval unavailable for knowledge base {} ({})", scope.id(), failure.getClass().getSimpleName());
            return List.of();
        }
    }

    private static String evidenceId(String kbId, String docId, String text) {
        // LightRAG reference_id 在不同问题中会复用，不能拿它做多问题去重或持久引用键。
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((kbId + '\0' + docId + '\0' + text).getBytes(StandardCharsets.UTF_8));
            return "graph:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
