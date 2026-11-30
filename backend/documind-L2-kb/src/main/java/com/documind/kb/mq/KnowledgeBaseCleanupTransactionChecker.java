package com.documind.kb.mq;

import cn.hutool.json.JSONUtil;
import com.documind.foundation.mq.producer.DelegatingTransactionListener;
import com.documind.foundation.mq.producer.TransactionChecker;
import com.documind.kb.dao.entity.KnowledgeBaseDO;
import com.documind.kb.dao.mapper.KnowledgeBaseMapper;
import com.documind.kb.mq.event.KnowledgeBaseCleanupEvent;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 知识库删除清理事务消息回查器
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeBaseCleanupTransactionChecker implements TransactionChecker<KnowledgeBaseCleanupEvent> {

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final DelegatingTransactionListener transactionListener;

    @Value("knowledge-base-cleanup_topic${unique-name:}")
    private String cleanupTopic;

    // 标记一个方法，让其在被 bean 初始化完成之后自动被容器调用一次。
    @PostConstruct
    public void init(){
        transactionListener.registerChecker(cleanupTopic, this);
    }

    @Override
    public Class<KnowledgeBaseCleanupEvent> bodyType() { return KnowledgeBaseCleanupEvent.class; }

    public boolean check(KnowledgeBaseCleanupEvent event){
        log.info("[事务回查] 知识库删除清理，消息体：{}", JSONUtil.toJsonStr(event));

        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectIncludingDeleted(event.getKbId());
        return kbDO != null && Integer.valueOf(1).equals(kbDO.getDeleted())
                && java.util.Objects.equals(kbDO.getCollectionName(), event.getCollectionName());
    }

}
