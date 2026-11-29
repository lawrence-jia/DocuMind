package com.documind.kb.service.impl;

import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.service.KnowledgeDocumentSourceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class DefaultKnowledgeDocumentSourceService implements KnowledgeDocumentSourceService {
    private final KnowledgeDocumentMapper documents;

    @Override
    public Map<String, Source> findEligible(String kbId, String collectionName, Collection<String> docIds) {
        if (kbId == null || kbId.isBlank() || collectionName == null || collectionName.isBlank()
                || docIds == null || docIds.isEmpty()) return Map.of();
        var ids = docIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        // 单条语句重新检查业务状态。图谱正文是文档级，有禁用块或没有有效块的文档整篇排除。
        var result = new LinkedHashMap<String, Source>();
        for (var row : documents.findEligibleSources(kbId, collectionName, ids)) {
            result.put(row.docId(), new Source(row.kbId(), row.docId(), row.docName(), row.fileType()));
        }
        return Map.copyOf(result);
    }
}
