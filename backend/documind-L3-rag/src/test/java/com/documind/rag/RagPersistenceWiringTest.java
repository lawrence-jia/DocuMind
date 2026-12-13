package com.documind.rag;

import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.ConversationController;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.dao.mapper.*;
import com.documind.rag.schedule.ChatTaskRecoveryJob;
import com.documind.rag.service.*;
import com.documind.repository.chat.ChatClient;
import com.documind.rag.retrieval.AdaptiveRag;
import com.documind.repository.rerank.ResourceLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagPersistenceWiringTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RagChatProperties.class)
    @Import({ConversationController.class, ConversationService.class, ChatTaskService.class, ChatTaskRecoveryJob.class})
    static class Wiring {
        @Bean AdaptiveRag adaptive() { return mock(AdaptiveRag.class); }
        @Bean ResourceLimiter limits() { return mock(ResourceLimiter.class); }
        @Bean RagChatService chat() { return mock(RagChatService.class); }
        @Bean ConversationMapper conversations() { return mock(ConversationMapper.class); }
        @Bean ChatMessageMapper messages() { return mock(ChatMessageMapper.class); }
        @Bean ChatTaskMapper tasks() { return mock(ChatTaskMapper.class); }
        @Bean KnowledgeBaseCatalog catalog() { return mock(KnowledgeBaseCatalog.class); }
        @Bean PlatformTransactionManager transactions() { return mock(PlatformTransactionManager.class); }
        @Bean com.documind.rag.attachment.ChatAttachmentService attachments() { return mock(com.documind.rag.attachment.ChatAttachmentService.class); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean LocalValidatorFactoryBean validator() { return new LocalValidatorFactoryBean(); }
    }

    @Test void persistenceComponentsWireWithoutProviderOrBroker() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class).run(context -> {
            assertNull(context.getStartupFailure());
            assertNotNull(context.getBean(ConversationController.class));
            assertNotNull(context.getBean(ChatTaskService.class));
            assertNotNull(context.getBean(ChatTaskRecoveryJob.class));
            assertTrue(context.getBeansOfType(ChatClient.class).isEmpty());
        });
    }

    @Test void invalidTaskTimeoutAndRecoveryPeriodFailBinding() {
        for (String property : new String[]{"rag.chat.task-timeout-seconds=0", "rag.chat.recovery-interval-ms=999"})
            new ApplicationContextRunner().withUserConfiguration(Wiring.class).withPropertyValues(property)
                    .run(context -> assertNotNull(context.getStartupFailure()));
    }

    @Test void emptyScopeWithoutAttachmentsIsRejectedBeforeStartingATask() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class).run(context -> {
            var service = context.getBean(ChatTaskService.class);
            var request = new RagChatRequest("问题", List.of(), null, "new-request");

            var failure = assertThrows(ClientException.class, () -> service.begin("user1", request));

            assertEquals("请选择知识库，或切换到直接对话", failure.getMessage());
            verify(context.getBean(ChatTaskMapper.class)).findRequest("user1", "new-request");
            verifyNoMoreInteractions(context.getBean(ChatTaskMapper.class));
            verifyNoInteractions(context.getBean(ConversationMapper.class), context.getBean(ChatMessageMapper.class),
                    context.getBean(PlatformTransactionManager.class));
        });
    }
}
