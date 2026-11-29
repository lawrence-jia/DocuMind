package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService;

/** 业务块与图谱证据共用文档元数据；历史 Vector 包装的 sourceType 区分向量/全文，全文 distance 为空。 */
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
