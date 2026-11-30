package com.documind.kb.mq;

import com.documind.foundation.mq.MessageWrapper;
import com.documind.kb.multimodal.ImageEnrichmentService;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "knowledge-image-enrichment_topic${unique-name:}",
        consumerGroup = "knowledge-image-enrichment_cg${unique-name:}",
        maxReconsumeTimes = 0,
        consumeTimeout = 30,
        consumeThreadNumber = 2)
public class DocumentImageConsumer implements RocketMQListener<String> {
    private final ImageEnrichmentService images;
    private final ObjectMapper json;

    public void onMessage(String payload) {
        try {
            var type =
                    json.getTypeFactory()
                            .constructParametricType(
                                    MessageWrapper.class, ImageEnrichmentService.Event.class);
            MessageWrapper<ImageEnrichmentService.Event> message = json.readValue(payload, type);
            images.process(message.getBody().id());
        } catch (Exception failure) {
            throw new IllegalStateException("图片任务暂未完成，持久 outbox 将恢复处理", failure);
        }
    }
}
