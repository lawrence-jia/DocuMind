package com.documind.kb.mq;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.mq.MessageWrapper;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.dao.mapper.KnowledgeDocumentExtractionMapper;
import com.documind.kb.mq.event.KnowledgeBaseCleanupEvent;
import com.documind.kb.service.impl.DocumentPostprocessingService;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.vector.VectorStoreAdmin;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 知识库删除清理 MQ 消费者
 * 负责异步回收知识库独占的底层物理资源：对象存储目录、向量空间等
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "knowledge-base-cleanup_topic${unique-name:}",
        consumerGroup = "knowledge-base-cleanup_cg${unique-name:}"
)
public class KnowledgeBaseCleanupConsumer implements RocketMQListener<MessageWrapper<KnowledgeBaseCleanupEvent>> {

    private final DocumentPostprocessingService postprocessing;
    private final FileStorageService fileStorageService;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final VectorStoreAdmin vectorStoreAdmin;
    private final KnowledgeDocumentExtractionMapper extractions;

    @Override
    public void onMessage(MessageWrapper<KnowledgeBaseCleanupEvent> message) {
        KnowledgeBaseCleanupEvent event = message.getBody();
        if (event == null) {
            return;
        }

        String collectionName = event.getCollectionName();
        var owner = knowledgeBaseMapper.selectIncludingDeleted(event.getKbId());
        if (owner == null || !Integer.valueOf(1).equals(owner.getDeleted())
                || !Objects.equals(owner.getCollectionName(), collectionName)) {
            throw new ServiceException("清理消息与已删除知识库的资源归属不匹配");
        }
        log.info("[消费者] 开始清理知识库物理资源，kbId={}, collectionName={}", event.getKbId(), collectionName);

        postprocessing.retireKnowledgeBase(event.getKbId());
        extractions.releaseKnowledgeBaseAssets(event.getKbId());
        extractions.deleteKnowledgeBase(event.getKbId());
        boolean allSucceeded = true;

        try {
            vectorStoreAdmin.dropVectorSpace(collectionName);
            log.info("清理向量空间成功，collectionName={}", collectionName);
        } catch (Exception e) {
            allSucceeded = false;
            log.error("清理向量空间失败，collectionName={}", collectionName, e);
        }

        try {
            fileStorageService.deleteKnowledgeSpace(collectionName);
            log.info("删除对象存储中的知识库目录成功，namespace={}", collectionName);
        } catch (Exception e) {
            allSucceeded = false;
            log.error("删除对象存储中的知识库目录失败，namespace={}", collectionName, e);
        }

        if (!allSucceeded) {
            throw new ServiceException("知识库物理资源清理存在失败项，触发重试");
        }
    }
}
