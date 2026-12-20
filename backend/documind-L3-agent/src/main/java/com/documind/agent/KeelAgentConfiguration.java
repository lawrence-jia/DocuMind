package com.documind.agent;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.kb.service.KnowledgeVectorSearchService;
import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.rerank.JevDecisionClient;
import com.documind.repository.rerank.ResourceLimiter;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.rag.service.AgentChat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.client.*;
import io.grpc.ManagedChannel;
import java.time.Duration;
import io.grpc.ManagedChannelBuilder;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.documind.rag.config.RagChatProperties.GroundingMode;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("keel.hooks.port")
class KeelAgentConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel keelChannel(@Value("${keel.host:127.0.0.1}") String host, @Value("${keel.port:9095}") int port) {
        var channel = ManagedChannelBuilder.forAddress(host, port);
        if (host.equals("127.0.0.1")) channel.usePlaintext();
        return channel.build();
    }

    @Bean
    KeelClient keelClient(ManagedChannel channel, @Value("${keel.service-token}") String token,
                          @Value("${keel.query-timeout:130s}") Duration timeout) {
        if (token.isBlank()) throw new IllegalArgumentException("缺少 Keel 部门服务令牌");
        return new KeelClient(channel, token, timeout);
    }

    @Bean
    AgentStore agentStore(DSLContext db, StringRedisTemplate redis, ObjectMapper json, @Value("${keel.hooks.agent-id}") String agent) {
        return new AgentStore(db, redis, json, agent);
    }

    @Bean
    AgentChat keelAgentChat(KeelClient client, AgentStore store, @Value("${keel.hooks.agent-id}") String agent,
                            ObjectMapper json, ChatAttachmentService attachments, ChatClient chat, ResourceLimiter limits) {
        return new KeelAgentChat(client, store, agent, json, new AgentAttachments(attachments, chat, limits, json));
    }

    @Bean
    AgentHooks docuMindHooks(AgentStore store, RagRetrievalService retrieval, RetrievalPipeline pipeline,
                            RagPromptBuilder prompts, RagChatProperties config, JevDecisionClient jev, ObjectMapper json,
                            KnowledgeBaseCatalog catalog, KnowledgeVectorSearchService search, ResourceLimiter limits,
                            @Value("${rag.agent.grounding-mode:OPEN}") String mode, ChatClient chat,
                            AiModelProperties models) {
        var sources = new AgentSources(catalog, search, limits);
        return new AgentHooks(store, new AgentEvidence(retrieval, pipeline, prompts, config, sources), new JevRouter(jev),
                json, GroundingMode.valueOf(mode.trim().toUpperCase()), new AgentAnswerRepair(chat, models), true);
    }

    @Bean OnRunStartHook agentStart(AgentHooks hooks) { return hooks::start; }
    @Bean BuildContextHook agentContext(AgentHooks hooks) { return hooks::context; }
    @Bean ExecuteToolHook searchTool(AgentHooks hooks) { return hooks.tool("search"); }
    @Bean ExecuteToolHook searchBatchTool(AgentHooks hooks) { return hooks.tool("search_batch"); }
    @Bean ExecuteToolHook listDocumentsTool(AgentHooks hooks) { return hooks.tool("list_documents"); }
    @Bean ExecuteToolHook readTool(AgentHooks hooks) { return hooks.tool("read"); }
    @Bean ExecuteToolHook readDocumentTool(AgentHooks hooks) { return hooks.tool("read_document"); }
    @Bean ExecuteToolHook graphTool(AgentHooks hooks) { return hooks.tool("query_knowledge_graph"); }
    @Bean ExecuteToolHook readBatchTool(AgentHooks hooks) { return hooks.tool("read_batch"); }
    @Bean ExecuteToolHook assessTool(AgentHooks hooks) { return hooks.tool("assess"); }
    @Bean FinalizeAnswerHook agentFinish(AgentHooks hooks) { return hooks::finish; }
}
