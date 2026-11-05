package com.documind.kb.service.impl;

import com.documind.kb.service.KnowledgeDocumentSourceService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class DefaultKnowledgeDocumentSourceService implements KnowledgeDocumentSourceService {
    private final JdbcTemplate jdbc;

    @Override
    public Map<String, Source> findEligible(String kbId, String collectionName, Collection<String> docIds) {
        if (kbId == null || kbId.isBlank() || collectionName == null || collectionName.isBlank()
                || docIds == null || docIds.isEmpty()) return Map.of();
        var ids = docIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        var args = new ArrayList<Object>();
        args.add(kbId);
        args.add(collectionName);
        args.addAll(ids);
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        // 单条语句重新检查业务状态，不能仅信任检索前读到的 Scope 或图谱 file_path。
        // KB 没有 enabled 列；ready + 未删除是其可用契约，文档另需 enabled=1。
        // 图谱正文是文档级，不能剥离禁用块：有禁用块的文档整篇排除，空文档也不能提供证据。
        var sources = jdbc.query("""
                SELECT d.kb_id, d.id, d.doc_name, d.file_type
                FROM t_knowledge_document d
                JOIN t_knowledge_base kb ON kb.id = d.kb_id
                WHERE kb.id = ? AND kb.collection_name = ?
                  AND kb.deleted = 0 AND kb.init_status = 'ready'
                  AND d.deleted = 0 AND d.enabled = 1
                  AND EXISTS (
                      SELECT 1 FROM t_knowledge_chunk c
                      WHERE c.doc_id = d.id AND c.kb_id = d.kb_id
                        AND c.deleted = 0 AND c.enabled = 1
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM t_knowledge_chunk c
                      WHERE c.doc_id = d.id AND c.kb_id = d.kb_id
                        AND c.deleted = 0 AND COALESCE(c.enabled, 0) <> 1
                  )
                  AND d.id IN (%s)
                """.formatted(placeholders), (rs, row) -> new Source(rs.getString("kb_id"),
                rs.getString("id"), rs.getString("doc_name"), rs.getString("file_type")), args.toArray());
        var result = new LinkedHashMap<String, Source>();
        for (var source : sources) result.put(source.docId(), source);
        return Map.copyOf(result);
    }
}
