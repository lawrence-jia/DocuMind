package com.documind.kb.service;

import java.util.Collection;
import java.util.Map;

/** 文档级证据的业务归属边界；图谱引用不能当作 t_knowledge_chunk 的主键使用。 */
public interface KnowledgeDocumentSourceService {
    /** 仅返回就绪库内未删除启用的文档；需有有效启用块且没有禁用块，标题以业务库为准。 */
    Map<String, Source> findEligible(String kbId, String collectionName, Collection<String> docIds);

    record Source(String kbId, String docId, String docName, String fileType) { }
}
