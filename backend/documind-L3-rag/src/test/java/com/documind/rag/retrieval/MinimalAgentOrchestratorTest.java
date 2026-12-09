package com.documind.rag.retrieval;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.chat.ChatRequest;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class MinimalAgentOrchestratorTest {

    private static RagEvidence evidence(String chunkId, String content, double distance) {
        return new RagEvidence.Vector(new Hit(chunkId, "doc-1", "kb-1", content, distance, "差旅制度.pdf", "pdf"));
    }

    private static ChatClient scriptedClient(List<String> replies, List<ChatRequest> captured) {
        var queue = new ArrayDeque<>(replies);
        return request -> {
            captured.add(request);
            return new ChatClient.Call() {
                @Override
                public void execute(ChatClient.DeltaListener listener) {
                    listener.onDelta(queue.removeFirst());
                }

                @Override
                public void cancel() {}
            };
        };
    }

    @Test
    void highConfidenceFastPathSkipsAgentWithZeroLlmCalls() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.25);
        var models = new AiModelProperties();
        var captured = new ArrayList<ChatRequest>();

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval, scriptedClient(List.of(), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "一线城市住宿上限 600 元", 0.12));

        var result = orchestrator.refine(
                "一线城市住宿上限是多少？", List.of("kb-1"), round0, List.of("一线城市住宿上限"), () -> false, List.of());

        assertEquals("FAST_PATH_HIGH_CONFIDENCE", result.earlyStopReason());
        assertEquals(0, result.steps());
        assertEquals(round0, result.evidence());
        assertTrue(captured.isEmpty());
        verifyNoInteractions(retrieval);
    }

    @Test
    void progressiveSearchParallelReadAndDedupContextTracker() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.10);
        properties.setMinimalAgentOverlapStopThreshold(0.80);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("fast-agent");
        var captured = new ArrayList<ChatRequest>();

        when(retrieval.retrieveRouted(any(), any(), any(), isNull(), isNull()))
                .thenReturn(List.of(
                        evidence("c2", "附件二规定总监审批可上浮 20%", 0.30),
                        evidence("c3", "附件三补充海外出差标准", 0.35)));

        String step1Search = """
                {"action":"search","queries":["附件二 例外审批"]}
                """;
        String step2Read = """
                {"action":"read","handles":["chunk://2","chunk://3"]}
                """;
        String step3Finish = """
                {"action":"finish","selected_handles":["chunk://2","chunk://1"]}
                """;

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval, scriptedClient(List.of(step1Search, step2Read, step3Finish), captured),
                models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "普通员工差旅标准见正文及附件二", 0.40));

        var result = orchestrator.refine(
                "总监审批例外上浮比例是多少？", List.of("kb-1"), round0, List.of("差旅标准", "附件二"), () -> false, List.of());

        assertEquals("FINISH", result.earlyStopReason());
        assertEquals(3, result.steps());
        assertEquals(1, result.searchCalls());
        assertEquals(1, result.readCalls());
        assertEquals(2, result.readChunkCount());
        assertEquals(2, result.addedEvidenceCount());
        assertFalse(result.degraded());
        assertEquals(List.of("c2", "c1", "c3"),
                result.evidence().stream().map(e -> ((RagEvidence.Vector) e).hit().chunkId()).toList());
        // Verify append-only messages preserve initial observation across steps
        assertEquals(6, captured.get(2).messages().size());
    }

    @Test
    void overlapPlateauStopsEarlyWithoutAnotherLlmTurn() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.10);
        properties.setMinimalAgentOverlapStopThreshold(0.75);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("fast-agent");
        var captured = new ArrayList<ChatRequest>();

        // 4 out of 5 returned chunks overlap with round0 (0.80 >= 0.75) -> OVERLAP_PLATEAU
        when(retrieval.retrieveRouted(any(), any(), any(), isNull(), isNull()))
                .thenReturn(List.of(
                        evidence("c1", "块1", 0.3),
                        evidence("c2", "块2", 0.3),
                        evidence("c3", "块3", 0.3),
                        evidence("c4", "块4", 0.3),
                        evidence("c5", "新块5", 0.3)));

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval, scriptedClient(List.of("{\"action\":\"search\",\"queries\":[\"补查\"]}"), captured),
                models, properties, new ObjectMapper());
        var round0 = List.of(
                evidence("c1", "块1", 0.3),
                evidence("c2", "块2", 0.3),
                evidence("c3", "块3", 0.3),
                evidence("c4", "块4", 0.3));

        var result = orchestrator.refine(
                "多跳问题", List.of("kb-1"), round0, List.of("子问题1", "子问题2"), () -> false, List.of());

        assertEquals("OVERLAP_PLATEAU", result.earlyStopReason());
        assertEquals(1, result.steps());
        assertEquals(1, result.searchCalls());
        assertEquals(1, captured.size());
    }

    @Test
    void redundantReadTriggersImmediateEarlyStopAndContextTrackerMessage() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.10);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("fast-agent");
        var captured = new ArrayList<ChatRequest>();

        String step1 = "{\"action\":\"read\",\"handles\":[\"chunk://1\"]}";
        String step2 = "{\"action\":\"read\",\"handles\":[\"chunk://1\"]}";

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval, scriptedClient(List.of(step1, step2), captured),
                models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "完整规则文本", 0.35));

        var result = orchestrator.refine(
                "规则细节？", List.of("kb-1"), round0, List.of("规则", "细节"), () -> false, List.of());

        assertEquals("REDUNDANT_READ", result.earlyStopReason());
        assertEquals(2, result.steps());
        assertEquals(2, result.readCalls());
        assertEquals(1, result.readChunkCount());
    }

    @Test
    void malformedJsonDegradesGracefully() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.10);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("fast-agent");
        var captured = new ArrayList<ChatRequest>();

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval, scriptedClient(List.of("not-json"), captured),
                models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "初始依据", 0.35));

        var result = orchestrator.refine(
                "复杂问题", List.of("kb-1"), round0, List.of("q1", "q2"), () -> false, List.of());

        assertTrue(result.degraded());
        assertEquals("DEGRADED", result.earlyStopReason());
        assertEquals(round0, result.evidence());
    }

    @Test
    void searchFailureDegradesAndUsesCustomInvoker() {
        var retrieval = mock(RagRetrievalService.class);
        when(retrieval.retrieveRouted(anyList(), any(), any(), isNull(), isNull()))
                .thenThrow(new IllegalStateException("search down"));
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.10);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("fast-agent");

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval, mock(ChatClient.class), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "初始依据", 0.35));

        var result = orchestrator.refine(
                "复杂问题", List.of("kb-1"), round0, List.of("q1", "q2"), () -> false, List.of(),
                req -> "{\"action\":\"search\",\"queries\":[\"补充词\"]}");

        assertTrue(result.degraded());
        assertEquals("DEGRADED", result.earlyStopReason());
        assertEquals(round0, result.evidence());
    }

    @Test
    void emptyRound0AllowsAgentToSearchAndRecover() {
        var retrieval = mock(RagRetrievalService.class);
        when(retrieval.retrieveRouted(anyList(), any(), any(), isNull(), isNull()))
                .thenReturn(List.of(evidence("c9", "补查召回的关键证据", 0.22)));
        var properties = new RagChatProperties();
        properties.setMinimalAgentEnabled(true);
        properties.setMinimalAgentFastPathMaxDistance(0.10);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("fast-agent");
        var captured = new ArrayList<ChatRequest>();

        var orchestrator = new MinimalAgentOrchestrator(
                retrieval,
                scriptedClient(List.of(
                        "{\"action\":\"search\",\"queries\":[\"核心实体\"]}",
                        "{\"action\":\"finish\",\"selected_handles\":[\"chunk://1\"]}"), captured),
                models, properties, new ObjectMapper());

        var result = orchestrator.refine(
                "复杂问题", List.of("kb-1"), List.of(), List.of("原始查询"), () -> false, List.of());

        assertEquals("FINISH", result.earlyStopReason());
        assertEquals(1, result.searchCalls());
        assertEquals(1, result.evidence().size());
        assertEquals("c9", ((RagEvidence.Vector) result.evidence().get(0)).hit().chunkId());
    }
}
