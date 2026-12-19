package com.documind.agent;

import com.documind.rag.attachment.ChatAttachmentService;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.rerank.ResourceLimiter;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.rag.service.AgentChat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.keel.client.*;
import com.keel.hook.Action;
import com.keel.hook.Facts;
import com.keel.hook.HookReply;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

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
    KeelClient keelClient(ManagedChannel channel, @Value("${keel.service-token}") String token) {
        if (token.isBlank()) throw new IllegalArgumentException("缺少 Keel 部门服务令牌");
        return new KeelClient(channel, token);
    }

    @Bean
    AgentStore agentStore(StringRedisTemplate redis, ObjectMapper json, @Value("${keel.hooks.agent-id}") String agent) {
        return new AgentStore(redis, json, agent);
    }

    @Bean
    AgentChat keelAgentChat(KeelClient client, AgentStore store, @Value("${keel.hooks.agent-id}") String agent,
                            ObjectMapper json, ChatAttachmentService attachments, ChatClient chat, ResourceLimiter limits) {
        return new KeelAgentChat(client, store, agent, json, new AgentAttachments(attachments, chat, limits, json));
    }

    @Bean
    AgentHooks docuMindHooks(AgentStore store, RagRetrievalService retrieval, RetrievalPipeline pipeline,
                            RagPromptBuilder prompts, RagChatProperties config, ObjectMapper json) {
        return new AgentHooks(store, new AgentEvidence(retrieval, pipeline, prompts, config), json);
    }

    @Bean OnRunStartHook agentStart(AgentHooks hooks) { return hooks::start; }
    @Bean BeforeRecallHook agentRecall() {
        // DocuMind supplies one canonical transcript including turns from both modes.
        return (ctx, question) -> HookReply.newBuilder().setAction(Action.SKIP).setFacts(Facts.getDefaultInstance()).build();
    }
    @Bean BuildContextHook agentContext(AgentHooks hooks) { return hooks::context; }
    @Bean ExecuteToolHook searchTool(AgentHooks hooks) { return hooks.tool("search"); }
    @Bean ExecuteToolHook readTool(AgentHooks hooks) { return hooks.tool("read"); }
    @Bean ExecuteToolHook assessTool(AgentHooks hooks) { return hooks.tool("assess"); }
    @Bean AfterLLMHook agentInspect(AgentHooks hooks) { return hooks::inspect; }
    @Bean FinalizeAnswerHook agentFinish(AgentHooks hooks) { return hooks::finish; }
}
