package com.documind.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.documind.kb.service.KnowledgeVectorSearchService.Hit;
import com.documind.kb.service.RetrievalPatchService;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.prompt.RagPromptBuilder;
import com.documind.rag.retrieval.RagEvidence;
import com.documind.rag.retrieval.RagRetrievalService;
import com.documind.rag.retrieval.RetrievalPipeline;
import com.documind.repository.rerank.JevDecisionClient;
import com.documind.repository.rerank.ResourceLimiter;
import com.documind.rag.service.QueryTermNormalizer;
import com.documind.rag.service.QueryRewriteService;
import com.documind.rag.service.RetrievalMemoryService;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.embedding.config.AiModelProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayDeque;
import java.util.List;

class RetrievalMemoryServiceTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void writesOnlyWhenVerifiedExpansionImprovesOriginalQueryAndPassesRegression(
            boolean preserved) {
        var retrieval = mock(RagRetrievalService.class);
        var patches = mock(RetrievalPatchService.class);
        var properties = new RagChatProperties();
        var models = new AiModelProperties();
        models.getChat().setDefaultModel("judge");
        var json = new ObjectMapper();
        var replies =
                new ArrayDeque<>(
                        List.of(
                                "{\"expansions\":[\"cache retention\"]}",
                                "{\"accepted\":true,\"index\":1,\"quote\":\"Cache lasts 72"
                                    + " hours.\",\"key\":\"offline data expiry\"}",
                                "{\"sufficient\":true}",
                                "{\"preserved\":" + preserved + "}"));
        ChatClient client =
                request ->
                        new ChatClient.Call() {
                            @Override
                            public void execute(ChatClient.DeltaListener listener) {
                                listener.onDelta(replies.removeFirst());
                            }

                            @Override
                            public void cancel() {}
                        };
        var service =
                new RetrievalMemoryService(
                        new RetrievalPipeline(retrieval, mock(QueryTermNormalizer.class), mock(QueryRewriteService.class),
                                new RagPromptBuilder(properties, json), mock(JevDecisionClient.class),
                                new ResourceLimiter(4,4,4,4,8,1500,false), client, models, properties),
                        patches,
                        properties,
                        models,
                        client,
                        json);
        when(retrieval.retrieveRouted(
                        anyList(),
                        any(),
                        eq(List.of(Kind.question)),
                        nullable(String.class),
                        any(), any()))
                .thenAnswer(
                        call -> {
                            List<RagRetrievalService.Target> targets = call.getArgument(0);
                            var queries = targets.get(0).questions();
                            String draft = call.getArgument(3);
                            if (queries.contains("cache retention") || draft != null) {
                                return evidence("retention", "Cache lasts 72 hours.");
                            }
                            return queries.contains("control")
                                    ? evidence("instructions", "Turn the device on.")
                                    : List.of();
                        });
        var source = new RetrievalPatchService.Source("retention", 1, 0, "Cache lasts 72 hours.");
        when(patches.locateOriginal("kb", List.of("retention"), source.quote())).thenReturn(source);
        when(patches.propose(eq("kb"), any())).thenReturn("draft");
        when(patches.publishMemory("kb", "draft")).thenReturn(true);

        var outcome =
                service.learn(
                        "kb",
                        new RetrievalMemoryService.Sample(
                                "sample", "offline data expiry", List.of("control")));
        assertEquals(preserved ? "published" : "replay_rejected", outcome.status());
        assertEquals("retention", outcome.chunkId());
        verify(patches)
                .propose(
                        "kb",
                        new RetrievalPatchService.Proposal(
                                Kind.question,
                                "erm/sample",
                                "offline data expiry",
                                null,
                                null,
                                List.of(source)));
        verify(patches, times(preserved ? 1 : 0)).publishMemory("kb", "draft");
        assertEquals(0, replies.size());
    }

    private List<RagEvidence> evidence(String id, String text) {
        return List.of(new RagEvidence.Vector(new Hit(id, "doc", "kb", text, 0.2, "Guide", "txt")));
    }
}
