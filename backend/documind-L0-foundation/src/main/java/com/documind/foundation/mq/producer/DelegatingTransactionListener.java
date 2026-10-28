package com.documind.foundation.mq.producer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQTransactionListener;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionListener;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionState;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.Message;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * 通用的 RocketMQ 事务消息监听器
 */
@Slf4j
@RocketMQTransactionListener
public class DelegatingTransactionListener implements RocketMQLocalTransactionListener {

    static final String HEADER_TX_ID = "TRANSACTION_CONTEXT_ID";
    static final String HEADER_TOPIC = "TRANSACTION_TOPIC";

    // ConcurrentMap 是多线程安全map
    // 这里可能多个请求各自发删除消息/各自注册闭包，Broker 异步回调可能同时进来，读写同一个 map
    private final ConcurrentMap<String, Consumer<Object>> localTransactionMap = new ConcurrentHashMap<>();

    private final ConcurrentMap<String, TransactionChecker<?>> checkerMap = new ConcurrentHashMap<>();

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    public void registerLocalTransaction(String txId, Consumer<Object> localTransaction){
        localTransactionMap.put(txId, localTransaction);
    }

    public void removeLocalTransaction(String txId) {
        localTransactionMap.remove(txId);
    }

    public void registerChecker(String topic, TransactionChecker<?> checker){
        checkerMap.put(topic, checker);
    }

    /**
     * 主动回调：RocketMQ 的 half 发送成功之后立即被调用
     * @param message
     * @param arg
     * @return
     */
    @Override
    public RocketMQLocalTransactionState executeLocalTransaction(Message message, Object arg){
        String txId = (String)message.getHeaders().get(HEADER_TX_ID);
        Consumer<Object> localTransaction = txId != null? localTransactionMap.remove(txId):null;
        if(localTransaction == null){
            log.error("[事务消息] 未找到本地事务逻辑, txId={}", txId);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        try{
            // 返回 COMMIT 前必须真正提交，不能加入调用方尚未提交的外层事务。
            var transaction = new TransactionTemplate(transactionManager);
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            transaction.executeWithoutResult(status -> localTransaction.accept(arg));
            return RocketMQLocalTransactionState.COMMIT;
        }catch (Exception e){
            log.error("[事务消息] 本地事务执行失败, txId={}", txId, e);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
    }

    /**
     * 事务回查： Broker 长等结果不来的时候来问
     * @param message
     * @return
     */
    @Override
    public RocketMQLocalTransactionState checkLocalTransaction(Message message){
        String topic = (String) message.getHeaders().get(HEADER_TOPIC);
        TransactionChecker<?> checker = topic != null ? checkerMap.get(topic) : null;
        if (checker == null) {
            log.warn("[事务消息] 回查时未找到 topic={} 对应的 checker, 默认 ROLLBACK", topic);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        try{
            boolean committed = checkBody(checker, message.getPayload());
            RocketMQLocalTransactionState state = committed
                    ? RocketMQLocalTransactionState.COMMIT
                    : RocketMQLocalTransactionState.ROLLBACK;
            log.info("[事务消息] 回查结果: topic={}, state={}", topic, state);
            return state;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            log.error("[事务消息] 无法解析回查消息，回滚 topic={}", topic, e);
            return RocketMQLocalTransactionState.ROLLBACK;
        } catch (Exception e) {
            log.error("[事务消息] 回查异常, topic={}", topic, e);
            return RocketMQLocalTransactionState.UNKNOWN;
        }
    }

    private <T> boolean checkBody(TransactionChecker<T> checker, Object payload) throws java.io.IOException {
        JsonNode wrapper = payload instanceof byte[] bytes ? objectMapper.readTree(bytes)
                : payload instanceof String text ? objectMapper.readTree(text) : objectMapper.valueToTree(payload);
        if (wrapper == null || !wrapper.hasNonNull("body")) throw new IllegalArgumentException("消息体缺失");
        T body = objectMapper.treeToValue(wrapper.get("body"), checker.bodyType());
        return checker.check(body);
    }

}
