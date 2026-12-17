package com.documind.rag.trace;

import com.documind.rag.TestIds;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagTraceRecorderTest {

    private final ObjectMapper json = new ObjectMapper();
    private final RagTraceMapper mapper = mock(RagTraceMapper.class);
    private final RagTraceRecorder recorder = new RagTraceRecorder(mapper, json, TestIds.create());

    @Test
    void recordsRootAndChildAndFinishesIdempotently() throws Exception {
        var trace = recorder.session("conv-1", "task-1", "user-1", "问题");
        trace.start();
        trace.startStage("RETRIEVAL", "混合检索与重排", "RagRetrievalService",
                "retrieveRouted", Map.of("kbIds", List.of("kb-1")));
        trace.completeStage(Map.of("evidenceCount", 3));
        trace.finish("SUCCESS", null, 42);
        trace.finish("FAILED", "迟到的错误", 42);

        var run = ArgumentCaptor.forClass(RagTraceMapper.RunInsert.class);
        verify(mapper).insertRun(run.capture());
        var nodes = ArgumentCaptor.forClass(RagTraceMapper.NodeInsert.class);
        verify(mapper, times(2)).insertNode(nodes.capture());
        var root = nodes.getAllValues().get(0);
        var child = nodes.getAllValues().get(1);
        assertEquals("ROOT", root.nodeType());
        assertEquals(0, root.depth());
        assertEquals(root.nodeId(), child.parentNodeId());
        assertEquals(run.getValue().traceId(), child.traceId());
        assertTrue(child.traceId().length() <= 20);
        assertTrue(child.nodeId().length() <= 20);

        var extra = ArgumentCaptor.forClass(String.class);
        verify(mapper).finishNode(eq(child.id()), eq("SUCCESS"), isNull(), any(), anyLong(), extra.capture());
        assertEquals("kb-1", json.readTree(extra.getValue()).get("kbIds").get(0).asText());
        assertEquals(3, json.readTree(extra.getValue()).get("evidenceCount").asInt());
        verify(mapper).finishNode(eq(root.id()), eq("SUCCESS"), isNull(), any(), anyLong(), eq("{}"));
        verify(mapper).finishRun(eq(run.getValue().id()), eq("SUCCESS"), isNull(), any(), anyLong(), anyString());
    }

    @Test
    void cancellationClosesActiveStageAndIgnoresLateWork() {
        var trace = recorder.session("conv-1", "task-1", "user-1", "问题");
        trace.start();
        trace.startStage("LLM_PROVIDER", "模型流式生成", "ChatClient", "newCall", Map.of("modelId", "model"));
        trace.finish("CANCELLED", null, 0);
        trace.completeStage(Map.of());
        trace.startStage("RETRIEVAL", "混合检索与重排", "RagRetrievalService", "retrieveRouted", Map.of());

        var nodes = ArgumentCaptor.forClass(RagTraceMapper.NodeInsert.class);
        verify(mapper, times(2)).insertNode(nodes.capture());
        String activeId = nodes.getAllValues().get(1).id();
        verify(mapper).finishNode(eq(activeId), eq("FAILED"), eq("任务已取消"), any(), anyLong(), anyString());
        verify(mapper, never()).finishNode(eq(activeId), eq("SUCCESS"), any(), any(), any(), any());
    }

    @Test
    void serializesQuestionAndTtftAndQueryServiceParsesThem() {
        var trace = recorder.session("conv-1", "task-1", "user-1", "文档里讲了什么？");
        trace.start();
        trace.markFirstToken();
        trace.finish("SUCCESS", null, 42);

        var extra = ArgumentCaptor.forClass(String.class);
        var traceId = ArgumentCaptor.forClass(String.class);
        verify(mapper).finishRun(traceId.capture(), eq("SUCCESS"), isNull(), any(), anyLong(), extra.capture());
        when(mapper.selectRunByTraceId(traceId.getValue())).thenReturn(new RagTraceMapper.RunRow(
                traceId.getValue(), "rag_chat", "RagChatService.run", "conv-1", "task-1", "user-1",
                "SUCCESS", null, LocalDateTime.now(), LocalDateTime.now(), 12L, extra.getValue(), "user-1"));

        var run = new RagTraceQueryService(mapper, json).detail(traceId.getValue()).run();
        assertEquals("文档里讲了什么？", run.question());
        assertNotNull(run.ttftMs());
        verify(mapper).insertNode(argThat(node -> "USER_TTFT".equals(node.nodeType())
                && run.ttftMs().equals(node.durationMs())));
    }

    @Test
    void failedRunInsertSkipsNodeWrites() {
        when(mapper.insertRun(any())).thenThrow(new IllegalStateException("db down"));
        var trace = recorder.session("conv-1", "task-1", "user-1", "问题");
        trace.start();
        trace.startStage("HISTORY", "会话历史加载", "RagHistoryStore", "load", Map.of());
        trace.completeStage(Map.of());
        trace.markFirstToken();
        trace.finish("SUCCESS", null, 42);

        verify(mapper).insertRun(any());
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void asyncBatchModeWritesViaExecuteBatchAndPreservesCausalOrder() {
        RagTraceMapper asyncMapper = mock(RagTraceMapper.class);
        RagTraceRecorder asyncRecorder = new RagTraceRecorder(asyncMapper, json, TestIds.create(), true, 64, 5000, 128);
        try {
            var trace = asyncRecorder.session("conv-a", "task-a", "user-a", "异步测试");
            trace.start();
            trace.startStage("RETRIEVAL", "混合检索", "RetrievalPipeline", "search", Map.of("k", 10));
            trace.completeStage(Map.of("hits", 5));
            trace.markFirstToken();
            trace.finish("SUCCESS", null, 88);
            asyncRecorder.flush();
        } finally {
            asyncRecorder.shutdown();
        }

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<RagTraceMapper.TraceOp>> captor = ArgumentCaptor.forClass(List.class);
        verify(asyncMapper, atLeastOnce()).executeBatch(captor.capture());
        List<RagTraceMapper.TraceOp> allOps = captor.getAllValues().stream().flatMap(List::stream).toList();
        assertEquals(7, allOps.size(), "all run, node and first-token events must be delivered");
        assertTrue(captor.getAllValues().size() < allOps.size(), "batching should reduce mapper calls");
        assertTrue(allOps.stream().anyMatch(op -> op instanceof RagTraceMapper.RunInsert));
        assertTrue(allOps.stream().anyMatch(op -> op instanceof RagTraceMapper.NodeInsert));
        assertTrue(allOps.stream().anyMatch(op -> op instanceof RagTraceMapper.NodeFinish));
        assertTrue(allOps.stream().anyMatch(op -> op instanceof RagTraceMapper.RunFinish));
        int firstRunInsert = -1, lastRunFinish = -1;
        for (int i = 0; i < allOps.size(); i++) {
            if (allOps.get(i) instanceof RagTraceMapper.RunInsert && firstRunInsert < 0) firstRunInsert = i;
            if (allOps.get(i) instanceof RagTraceMapper.RunFinish) lastRunFinish = i;
        }
        assertTrue(firstRunInsert >= 0 && lastRunFinish > firstRunInsert);
    }

    @Test
    void asyncBatchModeDropsGracefullyWhenQueueIsFull() {
        RagTraceMapper slowMapper = mock(RagTraceMapper.class);
        doAnswer(inv -> {
            Thread.sleep(200);
            return null;
        }).when(slowMapper).executeBatch(anyList());
        RagTraceRecorder asyncRecorder = new RagTraceRecorder(slowMapper, json, TestIds.create(), true, 1, 10, 2);
        try {
            assertDoesNotThrow(() -> {
                for (int i = 0; i < 10; i++) {
                    var t = asyncRecorder.session("c" + i, "t" + i, "u" + i, "q" + i);
                    t.start();
                    t.finish("SUCCESS", null, 1);
                }
            });
        } finally {
            asyncRecorder.shutdown();
        }
    }

    @Test
    void asyncBatchModeFallsBackToSingleWritesWhenBatchFails() {
        RagTraceMapper flakyMapper = mock(RagTraceMapper.class);
        doThrow(new IllegalStateException("batch error")).when(flakyMapper).executeBatch(anyList());
        // Fail only the first single write; remaining ops must still be persisted.
        doThrow(new IllegalStateException("bad row"))
                .doNothing()
                .when(flakyMapper).executeSingle(any());

        RagTraceRecorder asyncRecorder = new RagTraceRecorder(flakyMapper, json, TestIds.create(), true, 64, 5000, 128);
        try {
            var trace = asyncRecorder.session("conv-f", "task-f", "user-f", "fallback");
            trace.start();
            trace.finish("SUCCESS", null, 12);
            asyncRecorder.flush();
        } finally {
            asyncRecorder.shutdown();
        }
        verify(flakyMapper, atLeastOnce()).executeBatch(anyList());
        verify(flakyMapper, atLeast(3)).executeSingle(any());
    }
}
