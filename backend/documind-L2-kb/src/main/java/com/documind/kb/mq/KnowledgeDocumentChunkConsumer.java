package com.documind.kb.mq;

import com.documind.foundation.context.LoginUser;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.mq.MessageWrapper;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.service.KnowledgeDocumentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/** 消费失败即结束，不要求 MQ 重投；重复到达的消息由持久任务状态去重。 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(topic = "knowledge-document-chunk_topic${unique-name:}",
        consumerGroup = "knowledge-document-chunk_cg${unique-name:}", maxReconsumeTimes = 0, consumeTimeout = 60)
public class KnowledgeDocumentChunkConsumer implements RocketMQListener<String> {
    private final KnowledgeDocumentService documentService;
    private final ObjectMapper objectMapper;

    @Override
    public void onMessage(String payload) {
        try {
            var type = objectMapper.getTypeFactory().constructParametricType(MessageWrapper.class, KnowledgeDocumentChunkEvent.class);
            MessageWrapper<KnowledgeDocumentChunkEvent> message = objectMapper.readValue(payload, type);
            var event = message.getBody();
            UserContext.set(LoginUser.builder().username(event.getOperator()).build());
            documentService.executeChunk(event);
        } catch (Exception e) {
            // 包括解析错误或数据库暂不可用，均正常返回，不触发 MQ 重试。
            // 已领取但无法记录终态的任务，由截止时间恢复机制标为失败，不重新执行。
            log.error("文档分块消息消费失败，不自动重试", e);
        } finally {
            UserContext.clear();
        }
    }
}
