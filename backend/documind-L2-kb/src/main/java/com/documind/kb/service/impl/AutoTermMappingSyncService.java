package com.documind.kb.service.impl;

import cn.hutool.core.util.IdUtil;

import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Synchronizes automatically extracted alias/synonym pairs from ingested documents into Table 2
 * ({@code t_query_term_mapping}).
 *
 * <p>Protects manually curated rules ({@code source='MANUAL'}), prevents reverse cycles and
 * conflicting targets, and applies confidence-tiered activation:
 * <ul>
 *   <li>{@code confidence >= 0.90}: auto-enabled ({@code enabled=1, priority=200})</li>
 *   <li>{@code 0.75 <= confidence < 0.90}: staged as pending review ({@code enabled=0, priority=250})</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AutoTermMappingSyncService {
    static final double AUTO_ENABLE_CONFIDENCE = 0.90;
    static final double MIN_STAGE_CONFIDENCE = 0.75;
    static final int AUTO_ENABLED_PRIORITY = 200;
    static final int AUTO_STAGED_PRIORITY = 250;
    private static final String SYSTEM_USER = "auto_extractor";

    private final JdbcTemplate jdbc;

    public int extractAndUpsertFromDocument(
            KnowledgeDocumentDO doc, List<KnowledgeChunkDO> chunks) {
        if (doc == null || chunks == null || chunks.isEmpty()) {
            return 0;
        }
        List<String> chunkTexts =
                chunks.stream()
                        .filter(c -> c != null && !"parent_text".equals(c.getChunkType()))
                        .map(KnowledgeChunkDO::getContent)
                        .filter(text -> text != null && !text.isBlank())
                        .toList();
        var candidates = AutoTermAliasExtractor.extract(doc.getDocName(), chunkTexts);
        if (candidates.isEmpty()) {
            return 0;
        }

        int inserted = 0;
        for (var candidate : candidates) {
            if (candidate.confidence() < MIN_STAGE_CONFIDENCE) {
                continue;
            }
            if (hasConflictOrExisting(candidate.sourceTerm(), candidate.targetTerm())) {
                continue;
            }
            int enabled = candidate.confidence() >= AUTO_ENABLE_CONFIDENCE ? 1 : 0;
            int priority = enabled == 1 ? AUTO_ENABLED_PRIORITY : AUTO_STAGED_PRIORITY;
            String remark =
                    String.format(
                            "自动规则抽取 (doc=%s, conf=%.2f)", doc.getDocName(), candidate.confidence());
            if (remark.length() > 250) {
                remark = remark.substring(0, 250);
            }
            jdbc.update(
                    """
                    INSERT INTO t_query_term_mapping
                        (id, domain, source_term, target_term, match_type, priority, enabled, remark,
                         source, confidence, doc_id, kb_id, evidence, create_by, update_by, deleted)
                    VALUES (?, NULL, ?, ?, 1, ?, ?, ?, 'AUTO_RULE', ?, ?, ?, ?, ?, ?, 0)
                    """,
                    IdUtil.getSnowflakeNextIdStr(),
                    candidate.sourceTerm(),
                    candidate.targetTerm(),
                    priority,
                    enabled,
                    remark,
                    candidate.confidence(),
                    doc.getId(),
                    doc.getKbId(),
                    candidate.evidence(),
                    SYSTEM_USER,
                    SYSTEM_USER);
            inserted++;
        }
        return inserted;
    }

    /**
     * Checks whether an active global rule already covers this source term (protecting manual rules
     * and preventing conflicting targets) or would create a reverse cycle ({@code B -> A}).
     */
    private boolean hasConflictOrExisting(String sourceTerm, String targetTerm) {
        Integer count =
                jdbc.queryForObject(
                        """
                        SELECT count(*)
                        FROM t_query_term_mapping
                        WHERE deleted = 0 AND domain IS NULL
                          AND (
                              lower(source_term) = lower(?)
                              OR (lower(source_term) = lower(?) AND lower(target_term) = lower(?))
                          )
                        """,
                        Integer.class,
                        sourceTerm,
                        targetTerm,
                        sourceTerm);
        return count != null && count > 0;
    }
}
