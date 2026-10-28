package com.documind.kb.mq;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.mq.MessageWrapper;
import com.documind.kb.mq.event.KnowledgeBaseCleanupEvent;
import com.documind.repository.storage.FileStorageService;
import com.documind.repository.vector.VectorStoreAdmin;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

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

    private final FileStorageService fileStorageService;
    private final com.documind.kb.dao.mapper.KnowledgeBaseMapper knowledgeBaseMapper;

    @Autowired(required = false)
    private VectorStoreAdmin vectorStoreAdmin;

    @Override
    public void onMessage(MessageWrapper<KnowledgeBaseCleanupEvent> message) {
        KnowledgeBaseCleanupEvent event = message.getBody();
        if (event == null) {
            return;
        }

        String collectionName = event.getCollectionName();
        var owner = knowledgeBaseMapper.selectIncludingDeleted(event.getKbId());
        if (owner == null || !Integer.valueOf(1).equals(owner.getDeleted())
                || !java.util.Objects.equals(owner.getCollectionName(), collectionName)) {
            throw new ServiceException("清理消息与已删除知识库的资源归属不匹配");
        }
        log.info("[消费者] 开始清理知识库物理资源，kbId={}, collectionName={}", event.getKbId(), collectionName);

        boolean allSucceeded = true;

        // 1. 清理向量空间数据
        if (vectorStoreAdmin != null && collectionName != null) {
            try {
                vectorStoreAdmin.dropVectorSpace(collectionName);
                log.info("清理向量空间成功，collectionName={}", collectionName);
            } catch (Exception e) {
                allSucceeded = false;
                log.error("清理向量空间失败，collectionName={}", collectionName, e);
            }
        }

        // 2. 清理对象存储下的知识库目录（以 collectionName 为前缀的所有对象）
        if (collectionName != null) {
            try {
                fileStorageService.deleteKnowledgeSpace(collectionName);
                log.info("删除对象存储中的知识库目录成功，namespace={}", collectionName);
            } catch (Exception e) {
                allSucceeded = false;
                log.error("删除对象存储中的知识库目录失败，namespace={}", collectionName, e);
            }
        }

        if (!allSucceeded) {
            throw new ServiceException("知识库物理资源清理存在失败项，触发重试");
        }
    }
}
