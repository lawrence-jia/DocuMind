package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Backfills Table 1 ({@code t_kb_term_embedding}) and Table 2 ({@code t_query_term_mapping})
 * for already-ingested knowledge bases without re-chunking or re-embedding document chunks.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbTermBackfillService {
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeChunkMapper knowledgeChunkMapper;
    private final KbTermEmbeddingService termEmbeddings;
    private final AutoTermMappingSyncService autoTermMappings;

    public record BackfillResult(
            String kbId,
            int documentsProcessed,
            int chunksScanned,
            int termsIndexed,
            int aliasMappingsInserted) {}

    public BackfillResult backfillKnowledgeBase(String kbId) {
        if (kbId == null || kbId.isBlank()) {
            throw new ClientException("知识库 ID 不能为空");
        }
        KnowledgeBaseDO kb = knowledgeBaseMapper.selectById(kbId);
        if (kb == null || (kb.getDeleted() != null && kb.getDeleted() != 0)) {
            throw new ClientException("知识库不存在: " + kbId);
        }
        List<KnowledgeDocumentDO> docs =
                knowledgeDocumentMapper.selectList(
                        Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                                .eq(KnowledgeDocumentDO::getKbId, kbId)
                                .eq(KnowledgeDocumentDO::getDeleted, 0)
                                .eq(KnowledgeDocumentDO::getEnabled, 1)
                                .orderByAsc(KnowledgeDocumentDO::getId));
        int docsProcessed = 0;
        int chunksScanned = 0;
        int termsIndexed = 0;
        int aliasesInserted = 0;
        boolean vectorEnabled = Boolean.TRUE.equals(kb.getVectorEnabled());

        for (KnowledgeDocumentDO doc : docs) {
            List<KnowledgeChunkDO> chunks =
                    knowledgeChunkMapper.selectList(
                            Wrappers.lambdaQuery(KnowledgeChunkDO.class)
                                    .select(
                                            KnowledgeChunkDO::getId,
                                            KnowledgeChunkDO::getKbId,
                                            KnowledgeChunkDO::getDocId,
                                            KnowledgeChunkDO::getChunkType,
                                            KnowledgeChunkDO::getContent)
                                    .eq(KnowledgeChunkDO::getKbId, kbId)
                                    .eq(KnowledgeChunkDO::getDocId, doc.getId())
                                    .eq(KnowledgeChunkDO::getDeleted, 0)
                                    .eq(KnowledgeChunkDO::getEnabled, 1)
                                    .eq(KnowledgeChunkDO::getPublished, true)
                                    .ne(KnowledgeChunkDO::getChunkType, "parent_text"));
            if (chunks == null || chunks.isEmpty()) {
                continue;
            }
            docsProcessed++;
            chunksScanned += chunks.size();
            if (vectorEnabled) {
                termsIndexed += termEmbeddings.indexDocumentTerms(doc, kb, chunks);
            }
            aliasesInserted += autoTermMappings.extractAndUpsertFromDocument(doc, chunks);
        }
        log.info(
                "KB {} term backfill finished: docs={}, chunks={}, termsIndexed={}, aliasesInserted={}",
                kbId,
                docsProcessed,
                chunksScanned,
                termsIndexed,
                aliasesInserted);
        return new BackfillResult(kbId, docsProcessed, chunksScanned, termsIndexed, aliasesInserted);
    }
}
