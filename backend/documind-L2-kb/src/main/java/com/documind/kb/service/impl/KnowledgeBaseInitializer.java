package com.documind.kb.service.impl;

import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.repository.embedding.EmbeddingModelRegistry;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.vector.VectorStoreAdmin;
import com.documind.repository.vector.model.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.Date;

/** 初始化可重复执行；先持久化领取期限，再在事务外访问存储。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseInitializer {
    private final KnowledgeBaseMapper bases;
    private final FileStorageService files;
    private final VectorStoreAdmin vectors;
    private final EmbeddingModelRegistry models;
    private final KnowledgeScheduleProperties properties;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void initialize(String kbId) {
        Date lease = new Date(System.currentTimeMillis() + properties.getRunningTimeoutMinutes() * 60_000L);
        int claimed = bases.claimInitialization(kbId, lease);
        if (claimed == 0) return;
        String status = "ready", error = null;
        Date next = null;
        try {
            var kb = bases.selectById(kbId);

            files.createKnowledgeSpace(kb.getCollectionName());
            if(!Boolean.FALSE.equals(kb.getVectorEnabled())){
            var model=models.resolve(kb.getEmbeddingModel());
            vectors.ensureVectorSpace(VectorSpaceSpec.builder()
                    .spaceId(VectorSpaceId.builder().logicalName(kb.getCollectionName()).build())
                    .dimension(model.candidate().getDimension()).remark(kb.getName()).build());
            }
        } catch (Exception e) {
            status = "failed"; error = e.toString();
            next = new Date(System.currentTimeMillis() + 60_000L);
            log.warn("知识库资源初始化失败，保留记录等待重试: kbId={}", kbId, e);
        }
        // 过期执行不能覆盖后续领取；删除和修改也使用知识库行锁协调。
        bases.finishInitialization(kbId, lease, status, error, next);
    }
}
