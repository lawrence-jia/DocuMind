package com.documind.kb.service.impl;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.repository.vector.config.RagVectorProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.StringJoiner;

/**
 * pgvector 检索的业务过滤：向量保留不等于允许返回，业务表是启停状态的唯一来源。
 *
 * <p>当前使用 MATERIALIZED CTE 先筛出有效集合，再精确计算余弦距离并取 TopK，
 * 避免 HNSW 先取有限候选、过滤后不足 TopK 的问题。代价是此基线不走 HNSW 近似排序，
 * 大规模数据后续需要测量并引入带充分候选/回退机制的 ANN 路径，不能为了性能省略过滤。
 * 查询遵循 PostgreSQL 语句快照；禁用提交后的新查询会过滤，已开始的查询不被追溯取消。
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "rag.vector.type", havingValue = "pg", matchIfMissing = true)
public class PgKnowledgeVectorSearchService implements KnowledgeVectorSearchService {
    private final JdbcTemplate jdbcTemplate;
    private final RagVectorProperties vectorProperties;

    @Override
    public List<Hit> search(String collectionName, float[] queryVector, int topK) {
        if (collectionName == null || collectionName.isBlank()) throw new ClientException("向量空间不能为空");
        if (topK < 1 || topK > 200) throw new ClientException("topK 必须在 1 到 200 之间");
        if (queryVector == null || queryVector.length != vectorProperties.getDimension()) {
            throw new ClientException("查询向量维度不匹配");
        }
        StringJoiner literal = new StringJoiner(",", "[", "]");
        boolean nonzero = false;
        for (float value : queryVector) {
            if (!Float.isFinite(value)) throw new ClientException("查询向量包含非有限数值");
            nonzero |= value != 0;
            literal.add(Float.toString(value));
        }
        if (!nonzero) throw new ClientException("余弦检索不接受零向量");

        // 不先查向量 TopK 再在 Java 里过滤：否则最相似的禁用块会挤占有效结果名额。
        // 同时检查空间、文档和 kb 关联，阻止孤儿向量或错误归属被召回。
        // v.content = c.content 排除历史正文已改但向量未同步的数据；显式保存该块可修复。
        return jdbcTemplate.query("""
                WITH eligible AS MATERIALIZED (
                    SELECT v.id, c.doc_id, c.kb_id, c.content, v.embedding, d.doc_name, d.file_type
                    FROM t_knowledge_vector v
                    JOIN t_knowledge_chunk c ON c.id = v.id
                    JOIN t_knowledge_document d ON d.id = c.doc_id AND d.kb_id = c.kb_id
                    JOIN t_knowledge_base kb ON kb.id = d.kb_id AND kb.collection_name = v.collection_name
                    WHERE v.collection_name = ?
                      AND kb.deleted = 0
                      AND c.enabled = 1 AND c.deleted = 0
                      AND d.enabled = 1 AND d.deleted = 0
                      AND v.metadata->>'doc_id' = d.id
                      AND v.content = c.content
                      AND v.embedding IS NOT NULL
                )
                SELECT id, doc_id, kb_id, content, doc_name, file_type, embedding <=> ?::vector AS distance
                FROM eligible
                ORDER BY distance, id
                LIMIT ?
                """, (rs, rowNum) -> new Hit(rs.getString("id"), rs.getString("doc_id"),
                rs.getString("kb_id"), rs.getString("content"), rs.getDouble("distance"),
                rs.getString("doc_name"), rs.getString("file_type")),
                collectionName, literal.toString(), topK);
    }
}
