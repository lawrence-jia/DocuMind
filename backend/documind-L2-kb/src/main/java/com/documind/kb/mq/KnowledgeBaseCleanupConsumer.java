package com.documind.kb.mq;

import com.documind.foundation.mq.MessageWrapper;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.kb.mq.event.KnowledgeBaseCleanupEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/*
** 知识库删除清理 MQ 消费者
* 负责异步回收知识库独占的底层物理资源
*
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "knowledge=base-cleanup_topic${unique-name:}",
        consumerGroup = "knowledge-base-cleanup-cg${unique-name}"
)
public class KnowledgeBaseCleanupConsumer implements RocketMQListener<MessageWrapper<KnowledgeBaseCleanupEvent>> {

    @Override
    public void onMessage(MessageWrapper<KnowledgeBaseCleanupEvent> message){
        // todo 清理消息的消费者待实现
    }


}
