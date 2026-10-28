package com.documind.foundation.mq.producer;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.mq.MessageWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.core.*;
import org.apache.rocketmq.spring.support.RocketMQUtil;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TransactionMessageTest {
    private final ObjectMapper json = new ObjectMapper();
    private DelegatingTransactionListener listener;
    private PlatformTransactionManager transactions;
    private RocketMQTemplate template;
    private RocketMQProducerAdapter producer;
    record Body(String taskId, long version) { }

    @BeforeEach void setup() {
        listener = new DelegatingTransactionListener();
        transactions = mock(PlatformTransactionManager.class);
        ReflectionTestUtils.setField(listener, "transactionManager", transactions);
        ReflectionTestUtils.setField(listener, "objectMapper", json);
        template = mock(RocketMQTemplate.class);
        producer = new RocketMQProducerAdapter(template, listener);
    }
    private void checker(TransactionChecker<Body> checker) { listener.registerChecker("topic", checker); }
    private TransactionChecker<Body> acceptsBody() {
        return new TransactionChecker<>() {
            public Class<Body> bodyType() { return Body.class; }
            public boolean check(Body body) { return "task".equals(body.taskId()) && body.version() == 2; }
        };
    }
    private TransactionSendResult result(SendStatus send, LocalTransactionState local) {
        var result = new TransactionSendResult(); result.setSendStatus(send); result.setLocalTransactionState(local);
        return result;
    }
    @ParameterizedTest @ValueSource(strings = {"bytes", "string", "map", "object"})
    void transactionCheckRestoresTypedBody(String form) throws Exception {
        checker(acceptsBody());
        var wrapper = MessageWrapper.builder().body(new Body("task", 2)).build();
        Object payload = switch (form) {
            case "bytes" -> json.writeValueAsBytes(wrapper);
            case "string" -> json.writeValueAsString(wrapper);
            case "map" -> json.convertValue(wrapper, Map.class);
            default -> wrapper;
        };
        assertEquals(RocketMQLocalTransactionState.COMMIT, listener.checkLocalTransaction(
                MessageBuilder.withPayload(payload).setHeader(DelegatingTransactionListener.HEADER_TOPIC, "topic").build()));
    }
    @Test void checkWorksAfterActualRocketMqMessageConversion() throws Exception {
        checker(acceptsBody());
        var wire = new MessageExt(); wire.setTopic("topic");
        wire.putUserProperty(DelegatingTransactionListener.HEADER_TOPIC, "topic");
        wire.setBody(json.writeValueAsBytes(MessageWrapper.builder().body(new Body("task", 2)).build()));
        assertEquals(RocketMQLocalTransactionState.COMMIT, listener.checkLocalTransaction(RocketMQUtil.convertToSpringMessage(wire)));
    }
    @Test void mismatchedTaskRollsBack() {
        checker(acceptsBody());
        var payload = MessageWrapper.builder().body(new Body("different", 2)).build();
        assertEquals(RocketMQLocalTransactionState.ROLLBACK, listener.checkLocalTransaction(
                MessageBuilder.withPayload(payload).setHeader(DelegatingTransactionListener.HEADER_TOPIC, "topic").build()));
    }
    @Test void unreadableMessageRollsBackInsteadOfEndlessUnknownChecks() {
        checker(acceptsBody());
        assertEquals(RocketMQLocalTransactionState.ROLLBACK, listener.checkLocalTransaction(
                MessageBuilder.withPayload("{").setHeader(DelegatingTransactionListener.HEADER_TOPIC, "topic").build()));
    }
    @Test void databaseFailureDuringCheckRemainsUnknown() {
        checker(new TransactionChecker<>() {
            public Class<Body> bodyType() { return Body.class; }
            public boolean check(Body body) { throw new IllegalStateException("database unavailable"); }
        });
        assertEquals(RocketMQLocalTransactionState.UNKNOWN, listener.checkLocalTransaction(MessageBuilder
                .withPayload(MessageWrapper.builder().body(new Body("task", 2)).build())
                .setHeader(DelegatingTransactionListener.HEADER_TOPIC, "topic").build()));
    }
    @Test void localRollbackIsReportedToCallerAndClosureIsRemoved() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(template.sendMessageInTransaction(eq("topic"), any(Message.class), isNull())).thenAnswer(invocation -> {
            assertEquals(RocketMQLocalTransactionState.ROLLBACK, listener.executeLocalTransaction(RocketMQUtil.convertToSpringMessage(
                    RocketMQUtil.convertToRocketMessage(json, "UTF-8", "topic", invocation.getArgument(1))), null));
            return result(SendStatus.SEND_OK, LocalTransactionState.ROLLBACK_MESSAGE);
        });
        assertThrows(ServiceException.class, () -> producer.sendInTransaction("topic", "task", "test", new Body("task", 2),
                arg -> { throw new IllegalStateException("busy"); }));
        verify(transactions).rollback(any()); verify(transactions, never()).commit(any());
        assertEquals(0, ((Map<?,?>) ReflectionTestUtils.getField(listener, "localTransactionMap")).size());
    }
    @Test void confirmedCommitRunsCallbackOnce() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(template.sendMessageInTransaction(eq("topic"), any(Message.class), isNull())).thenAnswer(invocation -> {
            assertEquals(RocketMQLocalTransactionState.COMMIT, listener.executeLocalTransaction(RocketMQUtil.convertToSpringMessage(
                    RocketMQUtil.convertToRocketMessage(json, "UTF-8", "topic", invocation.getArgument(1))), null));
            return result(SendStatus.SEND_OK, LocalTransactionState.COMMIT_MESSAGE);
        });
        var calls = new AtomicInteger();
        producer.sendInTransaction("topic", "task", "test", new Body("task", 2), arg -> calls.incrementAndGet());
        assertEquals(1, calls.get()); verify(transactions).commit(any());
    }
    @Test void unknownSubmissionIsNotReportedAsSuccess() {
        when(template.sendMessageInTransaction(eq("topic"), any(Message.class), isNull()))
                .thenReturn(result(SendStatus.SEND_OK, LocalTransactionState.UNKNOW));
        var error = assertThrows(ServiceException.class, () -> producer.sendInTransaction("topic", "task", "test", new Body("task",2), arg -> {}));
        assertTrue(error.getMessage().contains("未确认"));
    }
    @Test void sendExceptionDoesNotLeakLocalClosure() {
        when(template.sendMessageInTransaction(eq("topic"), any(Message.class), isNull())).thenThrow(new IllegalStateException("offline"));
        assertThrows(IllegalStateException.class, () -> producer.sendInTransaction("topic", "task", "test", new Body("task",2), arg -> {}));
        assertEquals(0, ((Map<?,?>) ReflectionTestUtils.getField(listener, "localTransactionMap")).size());
    }
}
