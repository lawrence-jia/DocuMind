package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService;

/** 两种证据共用正文与文档元数据，但不混淆业务块 ID、向量距离和图谱排序分。 */
public sealed interface RagEvidence permits RagEvidence.Vector, RagEvidence.Graph {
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

    /** 文档级图谱证据；evidenceId 是正文稳定标识，不是业务 chunkId；score 仅为图谱通道分。 */
    record Graph(String evidenceId, String kbId, String docId, String content, double score,
                 String docName, String fileType) implements RagEvidence { }
}
