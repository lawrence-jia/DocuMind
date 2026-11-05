package com.documind.kb.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.dao.entity.KnowledgeChunkDO;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.entity.KnowledgeDocumentDO;
import com.documind.kb.dao.entity.KnowledgeDocumentChunkLogDO;
import com.documind.kb.dao.mapper.KnowledgeChunkMapper;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentMapper;
import com.documind.kb.enums.DocumentStatus;
import com.documind.kb.service.KnowledgeGraphSyncService;
import com.documind.repository.vector.VectorStoreService;
import com.documind.repository.vector.model.VectorChunk;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;
import java.util.Objects;

/** 只负责发布已经计算好的结果，不在持有事务和行锁时调用模型。 */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentIndexWriter {
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final VectorStoreService vectorStoreService;
    private final KnowledgeDocumentTaskService taskService;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeGraphSyncService graphSyncService;

    /**
     * MyBatis 与 PgVector 的 JdbcTemplate 使用同一数据源，删除、插入、计数和成功日志一起提交。
     * 放在独立 Bean 中让调用经过 Spring 事务代理，避免同类方法调用导致事务失效。
     */
    @Transactional(rollbackFor = Exception.class)
    public void replace(KnowledgeDocumentDO prepared, KnowledgeBaseDO kb, List<KnowledgeChunkDO> chunks,
                        List<VectorChunk> vectors, KnowledgeDocumentChunkLogDO chunkLog) {
        long start = System.currentTimeMillis();
        taskService.requireRunning(chunkLog);
        var currentKb = knowledgeBaseMapper.selectOne(new LambdaQueryWrapper<KnowledgeBaseDO>()
                .eq(KnowledgeBaseDO::getId, kb.getId()).last("FOR UPDATE"));
        if (currentKb == null || !Objects.equals(currentKb.getCollectionName(), kb.getCollectionName())
                || !Objects.equals(currentKb.getEmbeddingModel(), kb.getEmbeddingModel())) {
            throw new ClientException("知识库模型或向量空间已变化，结果未发布");
        }
        String docId = prepared.getId();
        String collectionName = kb.getCollectionName();

        chunkMapper.delete(new LambdaQueryWrapper<KnowledgeChunkDO>().eq(KnowledgeChunkDO::getDocId, docId));
        vectorStoreService.deleteDocumentVectors(collectionName, docId);
        for (KnowledgeChunkDO chunk : chunks) chunkMapper.insert(chunk);
        vectorStoreService.indexDocumentChunks(collectionName, docId, vectors);

        chunkLog.setStatus(DocumentStatus.SUCCESS.getCode());
        chunkLog.setChunkCount(chunks.size());
        chunkLog.setPersistDuration(System.currentTimeMillis() - start);
        chunkLog.setEndTime(new Date());
        chunkLog.setTotalDuration(chunkLog.getEndTime().getTime() - chunkLog.getStartTime().getTime());
        taskService.complete(chunkLog, prepared);

        documentMapper.update(new LambdaUpdateWrapper<KnowledgeDocumentDO>()
                .set(KnowledgeDocumentDO::getFileUrl, prepared.getFileUrl())
                .set(KnowledgeDocumentDO::getDocName, prepared.getDocName())
                .set(KnowledgeDocumentDO::getFileType, prepared.getFileType())
                .set(KnowledgeDocumentDO::getFileSize, prepared.getFileSize())
                .set(KnowledgeDocumentDO::getStatus, DocumentStatus.SUCCESS.getCode())
                .set(KnowledgeDocumentDO::getChunkCount, chunks.size())
                .set(KnowledgeDocumentDO::getUpdateTime, new Date())
                .eq(KnowledgeDocumentDO::getId, docId));

        // 只有真实整文发布成功后登记：回滚不触达远端，中途删除旧向量也不删除旧图。
        graphSyncService.syncDocument(docId);
    }
}
