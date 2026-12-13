package com.documind.rag;

import com.documind.kb.service.*;
import com.documind.repository.chat.ChatClient;
import com.documind.rag.retrieval.AdaptiveRag;
import com.documind.repository.rerank.ResourceLimiter;
import com.documind.repository.embedding.EmbeddingService;
import com.documind.repository.rerank.ConfiguredReranker;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.RagChatController;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagFrameworkWiringTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RagChatProperties.class)
    @Import({RagChatController.class, RagRetrievalService.class, RagPromptBuilder.class})
    static class Wiring {
        @Bean AdaptiveRag adaptive() { return mock(AdaptiveRag.class); }
        @Bean ResourceLimiter limits() { return mock(ResourceLimiter.class); }
        @Bean com.documind.rag.service.RagChatService chat() { return mock(com.documind.rag.service.RagChatService.class); }
        @Bean KnowledgeBaseCatalog catalog() { return mock(KnowledgeBaseCatalog.class); }
        @Bean EmbeddingService embeddings() { return mock(EmbeddingService.class); }
        @Bean KnowledgeVectorSearchService search() { return mock(KnowledgeVectorSearchService.class); }
        @Bean ConfiguredReranker reranker() { return mock(ConfiguredReranker.class); }
        @Bean RetrievalPatchService feedback() { return mock(RetrievalPatchService.class); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
    }
    @Test void skeletonWiresWithoutDatabaseBrokerOrFakeChatClient() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class).withPropertyValues("rag.chat.top-k=3").run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertEquals(3, ctx.getBean(RagChatProperties.class).getTopK());
            assertNotNull(ctx.getBean(RagRetrievalService.class));
            assertTrue(ctx.getBeansOfType(ChatClient.class).isEmpty());
        });
    }
    @Test void invalidRetrievalBudgetFailsConfigurationBinding() {
        new ApplicationContextRunner().withUserConfiguration(Wiring.class).withPropertyValues("rag.chat.top-k=0").run(ctx -> {
            assertNotNull(ctx.getStartupFailure());
        });
    }

}
