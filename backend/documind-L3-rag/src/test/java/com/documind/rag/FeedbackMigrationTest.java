package com.documind.rag;

import com.documind.foundation.context.*;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.controller.request.MessageFeedbackRequest;
import com.documind.rag.dao.entity.*;
import com.documind.rag.dao.mapper.*;
import com.documind.rag.mq.event.MessageFeedbackEvent;
import com.documind.rag.service.impl.MessageFeedbackServiceImpl;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FeedbackMigrationTest {
    private final MessageFeedbackMapper feedback=mock(MessageFeedbackMapper.class);
    private final ChatMessageMapper messages=mock(ChatMessageMapper.class);
    private final ConversationMapper conversations=mock(ConversationMapper.class);
    private final ChatTaskMapper tasks=mock(ChatTaskMapper.class);
    private final MessageQueueProducer producer=mock(MessageQueueProducer.class);
    private final MessageFeedbackServiceImpl service=new MessageFeedbackServiceImpl(feedback,messages,conversations,tasks,producer);
    @BeforeEach void user() { UserContext.set(LoginUser.builder().userId("owner").username("owner").role("user").build()); }
    @AfterEach void clear() { UserContext.clear(); }
    private void ready(String owner) {
        var message=new ChatMessageDO(); message.setId("message"); message.setUserId(owner); message.setConversationId("conversation"); message.setRole("assistant");
        when(messages.selectById("message")).thenReturn(message);
        var conversation=new ConversationDO(); conversation.setDeleted(0);
        when(conversations.selectOne(any())).thenReturn(conversation);
        when(conversations.lockOwned("owner","conversation")).thenReturn(conversation);
        var task=new ChatTaskDO(); task.setStatus("SUCCESS"); when(tasks.selectOne(any())).thenReturn(task);
    }
    @Test void deniesForeignMessageBeforeQueueSubmission() {
        ready("other"); var request=new MessageFeedbackRequest(); request.setVote(1);
        assertThrows(ClientException.class,()->service.submitFeedbackAsync("message",request));
        verifyNoInteractions(producer);
    }
    @Test void rejectsInvalidVoteBeforeQueueSubmission() {
        var request=new MessageFeedbackRequest(); request.setVote(0);
        assertThrows(ClientException.class,()->service.submitFeedbackAsync("message",request));
        verifyNoInteractions(producer);
    }
    @Test void lateEventsForDeletedConversationDoNotRestoreFeedback() {
        ready("owner"); when(conversations.lockOwned("owner","conversation")).thenReturn(null);
        service.submitFeedbackByEvent(MessageFeedbackEvent.builder().messageId("message").userId("owner").vote(1).eventVersion(42).build());
        verifyNoInteractions(feedback);
    }
    @Test void preservesAcceptedVersionInCancellationTombstone() {
        ready("owner");
        service.submitFeedbackByEvent(MessageFeedbackEvent.builder().messageId("message").userId("owner").cancelled(true).eventVersion(42).build());
        verify(feedback).upsertCancelledFeedback(argThat(row->row.getEventVersion()==42 && "owner".equals(row.getUserId())));
        verify(feedback,never()).upsertActiveFeedback(any());
    }
}
