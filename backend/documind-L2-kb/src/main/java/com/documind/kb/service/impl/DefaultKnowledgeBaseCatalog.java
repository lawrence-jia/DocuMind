package com.documind.kb.service.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.FallbackPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
@RequiredArgsConstructor
public class DefaultKnowledgeBaseCatalog implements KnowledgeBaseCatalog {
    private final KnowledgeBaseMapper bases;
    private final KnowledgeDocumentMapper documents;

    @Override public List<Scope> listReady() {
        // 排除软删除；初始化未完成的库不能成为问答来源。
        return bases.listReady().stream()
                .sorted(java.util.Comparator.comparing(KnowledgeBaseDO::getName, java.util.Comparator.nullsLast(String::compareTo)))
                .map(this::scope)
                .toList();
    }

    @Override public Scope requireReady(String kbId) {
        if (kbId == null || kbId.isBlank()) throw new ClientException("请选择知识库");
        var kb = bases.selectById(kbId);
        if (kb == null || !"ready".equals(kb.getInitStatus())) throw new ClientException("知识库不存在或尚未初始化完成");
        return scope(kb);
    }

    @Override public List<Document> listDocuments(String kbId, int limit) {
        requireReady(kbId);
        int size = Math.max(1, Math.min(limit, 100));
        return documents.listByKbId(kbId).stream()
                .filter(doc -> doc.getDeleted() == null || doc.getDeleted() == 0)
                .filter(doc -> doc.getEnabled() == null || doc.getEnabled() == 1)
                .filter(doc -> "completed".equalsIgnoreCase(doc.getStatus()) || "success".equalsIgnoreCase(doc.getStatus()))
                .sorted(java.util.Comparator.comparing(KnowledgeDocumentDO::getDocName,
                        java.util.Comparator.nullsLast(String::compareToIgnoreCase)))
                .limit(size)
                .map(doc -> new Document(doc.getId(), doc.getDocName(), doc.getFileType(),
                        doc.getChunkCount() == null ? 0 : doc.getChunkCount(), doc.getStatus(), doc.getSummary()))
                .toList();
    }

    private Scope scope(KnowledgeBaseDO kb) {
        return new Scope(kb.getId(), kb.getName(), kb.getCollectionName(), kb.getEmbeddingModel(),
                !Boolean.FALSE.equals(kb.getVectorEnabled()), !Boolean.FALSE.equals(kb.getKeywordEnabled()),
                FallbackPolicy.parse(kb.getFallbackPolicy()));
    }
}
