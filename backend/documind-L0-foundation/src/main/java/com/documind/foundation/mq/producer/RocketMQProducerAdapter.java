package com.documind.foundation.mq.producer;

import cn.hutool.core.util.StrUtil;
import com.documind.foundation.exceptions.ServiceException;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.SendStatus;
import com.documind.foundation.mq.MessageWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;

import java.util.UUID;
import java.util.function.Consumer;

@Slf4j
@RequiredArgsConstructor
public class RocketMQProducerAdapter implements MessageQueueProducer {

    private final RocketMQTemplate rocketMQTemplate;

    private final DelegatingTransactionListener transactionListener;

    @Override
    public SendResult send(String topic, String keys, String bizDesc, Object body) {
        keys = StrUtil.isEmpty(keys) ? UUID.randomUUID().toString() : keys;

        Message<MessageWrapper<Object>> message = MessageBuilder
                .withPayload(MessageWrapper.builder().keys(keys).body(body).build())
                .setHeader(MessageConst.PROPERTY_KEYS,keys)
                .build();

        SendResult sendResult;
        try{
            sendResult = rocketMQTemplate.syncSend(topic, message);
        }catch (Throwable ex){
            log.error("[生产者] {} - 消息发送失败，topic: {}, keys: {}", bizDesc, topic, keys, ex);
            throw ex;
        }
        log.info("[生产者] {} - 发送结果: {}, 消息ID: {}, Keys: {}", bizDesc, sendResult.getSendStatus(), sendResult.getMsgId(), keys);
        return sendResult;
    }

    @Override
    public void sendInTransaction(String topic, String keys, String bizDesc, Object body, Consumer<Object> localTransaction) {
        keys = StrUtil.isEmpty(keys) ? UUID.randomUUID().toString() : keys;

        // 将 发送的消息 和 本地事务闭包 关联起来
        String txId = UUID.randomUUID().toString();
        // 将 本地事务闭包 暂存到 Listener
        transactionListener.registerLocalTransaction(txId, localTransaction);

        Message<MessageWrapper<Object>> message = MessageBuilder
                .withPayload(MessageWrapper.builder().keys(keys).body(body).build())
                .setHeader(MessageConst.PROPERTY_KEYS,keys)
                .setHeader(DelegatingTransactionListener.HEADER_TX_ID, txId)
                .setHeader(DelegatingTransactionListener.HEADER_TOPIC, topic)
                .build();

        TransactionSendResult sendResult;
        try{
            sendResult = rocketMQTemplate.sendMessageInTransaction(topic, message, null);
        }catch (Throwable ex){
            log.error("[生产者] {} - 事务消息发送失败，topic: {}, keys: {}", bizDesc, topic, keys, ex);
            throw ex;
        } finally {
            // 包括发送失败、回调未执行的路径，避免内存闭包残留。
            transactionListener.removeLocalTransaction(txId);
        }

        log.info("[生产者] {} - 事务消息发送结果: {}, 本地事务状态: {}, 消息ID: {}, Keys: {}",
                bizDesc, sendResult.getSendStatus(), sendResult.getLocalTransactionState(), sendResult.getMsgId(), keys);
        if (sendResult.getLocalTransactionState() == LocalTransactionState.ROLLBACK_MESSAGE) {
            throw new ServiceException("任务提交失败，本地事务已回滚，请刷新后重试");
        }
        if (sendResult.getSendStatus() != SendStatus.SEND_OK
                || sendResult.getLocalTransactionState() != LocalTransactionState.COMMIT_MESSAGE) {
            throw new ServiceException("任务提交结果未确认，请刷新文档状态后确认，请勿重复点击");
        }

    }
}
