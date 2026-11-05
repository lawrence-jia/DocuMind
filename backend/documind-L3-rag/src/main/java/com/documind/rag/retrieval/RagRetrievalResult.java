package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import java.util.List;

/** evidence 为最终排序的 Prompt 候选；hits 只含其中真实的向量块，兼容既有调用者。 */
public record RagRetrievalResult(KnowledgeBaseCatalog.Scope scope, List<KnowledgeVectorSearchService.Hit> hits,
                                 List<RagEvidence> evidence) {
    public RagRetrievalResult {
        hits = List.copyOf(hits);
        evidence = List.copyOf(evidence);
    }

    public RagRetrievalResult(KnowledgeBaseCatalog.Scope scope, List<KnowledgeVectorSearchService.Hit> hits) {
        this(scope, hits, hits.stream().<RagEvidence>map(RagEvidence.Vector::new).toList());
    }

    public static RagRetrievalResult fromEvidence(KnowledgeBaseCatalog.Scope scope, List<RagEvidence> evidence) {
        var hits = evidence.stream().filter(RagEvidence.Vector.class::isInstance)
                .map(RagEvidence.Vector.class::cast).map(RagEvidence.Vector::hit).toList();
        return new RagRetrievalResult(scope, hits, evidence);
    }

    public boolean hasEvidence() {
        return evidence.stream().anyMatch(item -> item.content() != null && !item.content().isBlank());
    }
}
