package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService;

/** 检索业务块证据；sourceType 区分向量/全文，全文 distance 为空。 */
public sealed interface RagEvidence permits RagEvidence.Vector {
    String kbId();
    String docId();
    String content();
    String docName();
    String fileType();

    record Vector(KnowledgeVectorSearchService.Hit hit) implements RagEvidence {
        @Override public String kbId() { return hit.kbId(); }
        @Override public String docId() { return hit.docId(); }
        @Override public String content() { return hit.content(); }
        @Override public String docName() { return hit.docName(); }
        @Override public String fileType() { return hit.fileType(); }
    }
}
