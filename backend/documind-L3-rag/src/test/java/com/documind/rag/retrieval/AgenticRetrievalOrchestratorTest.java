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
import static org.mockito.Mockito.*;

class AgenticRetrievalOrchestratorTest {

    private static RagEvidence evidence(String chunkId, String content) {
        return new RagEvidence.Vector(new Hit(chunkId, "doc-1", "kb-1", content, 0.1, "差旅制度.pdf", "pdf"));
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
    void disabledFlagPassesThroughWithoutGateCall() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(false);
        var models = new AiModelProperties();
        var captured = new ArrayList<ChatRequest>();

        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "标准上限 500 元"));

        var result = orchestrator.refine("差旅上限是多少？", List.of("kb-1"), round0, () -> false, List.of());

        assertEquals(round0, result.evidence());
        assertTrue(result.round1Sufficient());
        assertEquals(0, result.followUpRounds());
        assertFalse(result.degraded());
        assertTrue(captured.isEmpty());
        verifyNoInteractions(retrieval);
    }

    @Test
    void sufficientRound1StopsImmediatelyAndReordersByValidatedHandles() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        properties.setAgenticGateModel("fast-gate");
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        String gateJson = """
                ```json
                {
                  "sufficient": true,
                  "confirmed_facts": [{"fact": "一线城市上限 600 元", "handles": ["chunk://2"]}],
                  "unresolved_gaps": [],
                  "follow_up_queries": [],
                  "selected_handles": ["chunk://2", "chunk://999", "chunk://1"]
                }
                ```
                """;
        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(gateJson), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "一般城市 400 元"), evidence("c2", "一线城市 600 元"));

        var result = orchestrator.refine("一线城市差旅上限？", List.of("kb-1"), round0, () -> false, List.of());

        assertTrue(result.round1Sufficient());
        assertEquals(0, result.followUpRounds());
        assertEquals(0, result.addedEvidenceCount());
        assertFalse(result.degraded());
        assertEquals(1, captured.size());
        assertEquals("fast-gate", captured.get(0).modelId());
        assertEquals(List.of("c2", "c1"),
                result.evidence().stream().map(e -> ((RagEvidence.Vector) e).hit().chunkId()).toList());
        verifyNoInteractions(retrieval);
    }

    @Test
    void insufficientRound1TriggersFollowUpAndDeduplicatesReadSet() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        properties.setAgenticMaxFollowUpRounds(1);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        String round1Gate = """
                {
                  "sufficient": false,
                  "confirmed_facts": [{"fact": "特殊情况见附件二", "handles": ["chunk://1"]}],
                  "unresolved_gaps": ["缺少附件二的例外条件"],
                  "follow_up_queries": ["差旅制度 附件二 例外条件"],
                  "selected_handles": ["chunk://1"]
                }
                """;
        String round2Gate = """
                {
                  "sufficient": true,
                  "confirmed_facts": [{"fact": "附件二规定总监审批可上浮20%", "handles": ["chunk://2"]}],
                  "unresolved_gaps": [],
                  "follow_up_queries": [],
                  "selected_handles": ["chunk://2", "chunk://1"]
                }
                """;

        when(retrieval.retrieveRouted(any(), any(), any(), isNull(), isNull(), isNull(), anyList(), anyString()))
                .thenReturn(List.of(
                        evidence("c1", "特殊情况见附件二"),
                        evidence("c2", "附件二：总监审批可上浮20%")));

        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(round1Gate, round2Gate), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "特殊情况见附件二"));

        var result = orchestrator.refine("特殊情况差旅怎么报销？", List.of("kb-1"), round0, () -> false, List.of());

        assertFalse(result.round1Sufficient());
        assertEquals(1, result.followUpRounds());
        assertEquals(1, result.addedEvidenceCount());
        assertEquals(List.of("差旅制度 附件二 例外条件"), result.followUpQueries());
        assertFalse(result.degraded());
        assertEquals(List.of("c2", "c1"),
                result.evidence().stream().map(e -> ((RagEvidence.Vector) e).hit().chunkId()).toList());
        verify(retrieval, times(1)).retrieveRouted(
                any(), any(), any(), isNull(), isNull(), isNull(),
                argThat(list -> list.size() == 1),
                argThat(ctx -> ctx != null && ctx.contains("缺少附件二的例外条件")));
    }

    @Test
    void malformedGateResponseDegradesGracefullyToRound0Evidence() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of("not-valid-json"), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "标准上限 500 元"));

        var result = orchestrator.refine("差旅上限？", List.of("kb-1"), round0, () -> false, List.of());

        assertTrue(result.degraded());
        assertEquals(0, result.followUpRounds());
        assertEquals(round0, result.evidence());
        verifyNoInteractions(retrieval);
    }

    @Test
    void stopsEarlyWhenFollowUpAddsNoNewChunks() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        properties.setAgenticMaxFollowUpRounds(2);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        String round1Gate = """
                {
                  "sufficient": false,
                  "confirmed_facts": [],
                  "unresolved_gaps": ["缺附件二"],
                  "follow_up_queries": ["附件二"],
                  "selected_handles": ["chunk://1"]
                }
                """;
        when(retrieval.retrieveRouted(any(), any(), any(), isNull(), isNull(), isNull(), anyList(), anyString()))
                .thenReturn(List.of(evidence("c1", "特殊情况见附件二")));

        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(round1Gate), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "特殊情况见附件二"));

        var result = orchestrator.refine("附件二说了什么？", List.of("kb-1"), round0, () -> false, List.of());

        assertEquals(1, result.followUpRounds());
        assertEquals(0, result.addedEvidenceCount());
        assertEquals(1, captured.size());
        verify(retrieval, times(1)).retrieveRouted(any(), any(), any(), isNull(), isNull(), isNull(), anyList(), anyString());
    }

    @Test
    void selectedHandlesPromotesSelectedWhilePreservingAllRound0AndRespectingCap() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        properties.setAgenticMaxEvidenceCount(3);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        String gateJson = """
                {
                  "sufficient": true,
                  "confirmed_facts": [{"fact": "仅需第二条", "handles": ["chunk://2"]}],
                  "unresolved_gaps": [],
                  "follow_up_queries": [],
                  "selected_handles": ["chunk://2"]
                }
                """;
        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(gateJson), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "第一跳背景"), evidence("c2", "核心依据"), evidence("c3", "补充背景"));

        var result = orchestrator.refine("核心问题？", List.of("kb-1"), round0, () -> false, List.of());

        assertFalse(result.degraded());
        assertEquals(List.of("c2", "c1", "c3"),
                result.evidence().stream().map(e -> ((RagEvidence.Vector) e).hit().chunkId()).toList());
    }

    @Test
    void fastPathSkipsGateOnSingleHighConfidenceHit() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        properties.setAgenticFastPathMaxDistance(0.35);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(), captured), models, properties, new ObjectMapper());
        var round0 = List.of(evidence("c1", "直接命中证据"));

        var result = orchestrator.refine(
                "单跳问题？",
                List.of("kb-1"),
                round0,
                () -> false,
                List.of(),
                null,
                com.documind.rag.service.QueryRewriteService.QueryType.SINGLE);

        assertTrue(result.round1Sufficient());
        assertEquals(0, result.followUpRounds());
        assertEquals(0, captured.size());
    }

    @Test
    void skipPostFollowUpGatePreservesFollowUpEvidenceWithStratifiedQuota() {
        var retrieval = mock(RagRetrievalService.class);
        var properties = new RagChatProperties();
        properties.setAgenticRetrievalEnabled(true);
        properties.setAgenticMaxFollowUpRounds(1);
        properties.setAgenticMaxEvidenceCount(4);
        properties.setAgenticSkipPostFollowUpGate(true);
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("main-model");
        var captured = new ArrayList<ChatRequest>();

        String round1Gate = """
                {
                  "sufficient": false,
                  "unresolved_gaps": ["缺配偶"],
                  "follow_up_queries": ["Erik Erikson spouse"],
                  "selected_handles": ["chunk://1"]
                }
                """;
        when(retrieval.retrieveRouted(any(), any(), any(), isNull(), isNull(), isNull(), anyList(), anyString()))
                .thenReturn(List.of(evidence("f1", "Joan Erikson is spouse"), evidence("f2", "Extra follow-up")));

        var orchestrator = new AgenticRetrievalOrchestrator(
                retrieval, scriptedClient(List.of(round1Gate), captured), models, properties, new ObjectMapper());
        var round0 = List.of(
                evidence("r1", "Young Man Luther by Erik Erikson"),
                evidence("r2", "Noise 2"),
                evidence("r3", "Noise 3"),
                evidence("r4", "Noise 4"));

        var result = orchestrator.refine("Who is the spouse?", List.of("kb-1"), round0, () -> false, List.of());

        assertEquals(1, result.followUpRounds());
        assertEquals(1, captured.size());
        var ids = result.evidence().stream().map(e -> ((RagEvidence.Vector) e).hit().chunkId()).toList();
        assertTrue(ids.contains("f1"));
        assertTrue(ids.contains("r1"));
    }
}
