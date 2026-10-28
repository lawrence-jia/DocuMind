package com.documind.kb.mq;

import com.documind.foundation.context.UserContext;
import com.documind.foundation.mq.MessageWrapper;
import com.documind.kb.mq.event.KnowledgeDocumentChunkEvent;
import com.documind.kb.service.KnowledgeDocumentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class KnowledgeDocumentChunkConsumerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final KnowledgeDocumentService documents = mock(KnowledgeDocumentService.class);
    private final KnowledgeDocumentChunkConsumer consumer = new KnowledgeDocumentChunkConsumer(documents, json);
    private String payload() throws Exception {
        var event = KnowledgeDocumentChunkEvent.builder().docId("doc").kbId("kb")
                .taskId("task").taskVersion(1L).operator("tester").build();
        return json.writeValueAsString(MessageWrapper.builder().body(event).build());
    }
    @Test void failedExecutionIsAcknowledgedWithoutAnotherAttempt() throws Exception {
        when(documents.executeChunk(any())).thenReturn(false);
        assertDoesNotThrow(() -> consumer.onMessage(payload()));
        verify(documents, times(1)).executeChunk(any());
        assertNull(UserContext.getUsername());
    }
    @Test void unexpectedDatabaseFailureIsAcknowledgedAndContextIsCleared() throws Exception {
        when(documents.executeChunk(any())).thenThrow(new IllegalStateException("database unavailable"));
        assertDoesNotThrow(() -> consumer.onMessage(payload()));
        verify(documents, times(1)).executeChunk(any());
        assertNull(UserContext.getUsername());
    }
    @Test void malformedMessageIsAcknowledgedWithoutCallingBusinessCode() {
        assertDoesNotThrow(() -> consumer.onMessage("{")); verifyNoInteractions(documents);
    }
    @Test void consumerExplicitlyDisablesBrokerRetries() {
        var config = KnowledgeDocumentChunkConsumer.class.getAnnotation(RocketMQMessageListener.class);
        assertEquals(0, config.maxReconsumeTimes());
    }
}
