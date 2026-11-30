package com.documind.rag.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RagTraceRecorderTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void identifiersFitNodeTraceIdColumn() {
        FakeMapper mapper = new FakeMapper();
        RagTraceRecorder recorder = new RagTraceRecorder(mapper, json);

        RagTraceRecorder.TraceSession session = recorder.startRun("rag_chat", "RagChatService.run",
                "conv-1", "task-1", "user-1", "问题", Map.of());
        String nodeId = session.startNode(session.rootNodeId(), 1, "HISTORY", "会话历史加载",
                "RagHistoryStore", "load", Map.of());

        assertTrue(session.traceId().length() <= 20, "traceId 必须适配 VARCHAR(20)");
        assertTrue(nodeId.length() <= 20, "nodeId 必须适配 VARCHAR(20)");
        assertTrue(mapper.runs.get(0).traceId().length() <= 20);
    }

    @Test
    void recordsRootAndChildAndFinishesIdempotently() {
        FakeMapper mapper = new FakeMapper();
        RagTraceRecorder recorder = new RagTraceRecorder(mapper, json);

        RagTraceRecorder.TraceSession session = recorder.startRun("rag_chat", "RagChatService.run",
                "conv-1", "task-1", "user-1", "问题", Map.of());
        String child = session.startNode(session.rootNodeId(), 1, "RETRIEVAL", "混合检索与重排",
                "RagRetrievalService", "retrieval.retrieveRouted", Map.of("kbIds", List.of("kb-1")));
        session.finishNode(child, "SUCCESS", null, Map.of("evidenceCount", 3));
        session.finish("SUCCESS", null, Map.of());
        session.finish("SUCCESS", null, Map.of());

        assertEquals(2, mapper.nodes.size(), "应记录 ROOT + 1 个子节点");
        assertEquals(1, mapper.finishRunCalls, "finish 必须幂等");
        RagTraceMapper.NodeInsert root = mapper.nodes.values().iterator().next();
        assertEquals("ROOT", root.nodeType());
        assertEquals(0, root.depth());
        // 主键必须与 node_id 一致，否则 finishNode 无法回写。
        assertTrue(mapper.nodes.containsKey(child), "finishNode 使用的 id 必须能命中已插入节点");
        assertTrue(mapper.finishedNodes.keySet().stream().allMatch(mapper.nodes::containsKey),
                "所有 finishNode 调用都必须命中真实节点主键");
        assertTrue(mapper.finishedNodes.get(child).contains("evidenceCount"));
    }

    @Test
    void serializesQuestionAndTtftAndQueryServiceParsesThem() {
        FakeMapper mapper = new FakeMapper();
        RagTraceRecorder recorder = new RagTraceRecorder(mapper, json);

        RagTraceRecorder.TraceSession session = recorder.startRun("rag_chat", "RagChatService.run",
                "conv-1", "task-1", "user-1", "文档里讲了什么？", Map.of());
        session.markFirstToken();
        session.finish("SUCCESS", null, Map.of("answerChars", 42));

        RagTraceRunVO run = new RagTraceQueryService(mapper, json).detail(session.traceId()).run();
        assertEquals("文档里讲了什么？", run.question());
        assertNotNull(run.ttftMs());
        assertTrue(run.ttftMs() >= 0);
        assertEquals("SUCCESS", run.status());
        assertEquals("user-1", run.userId());
        assertEquals("user-1", run.username());
    }

    @Test
    void persistenceFailuresNeverEscape() {
        FakeMapper mapper = new FakeMapper();
        mapper.explode = true;
        RagTraceRecorder recorder = new RagTraceRecorder(mapper, json);

        RagTraceRecorder.TraceSession session = assertDoesNotThrow(() -> recorder.startRun("rag_chat",
                "RagChatService.run", "conv-1", "task-1", "user-1", "问题", Map.of()));
        String child = assertDoesNotThrow(() -> session.startNode(session.rootNodeId(), 1, "HISTORY",
                "会话历史加载", "RagHistoryStore", "load", Map.of()));
        assertDoesNotThrow(() -> session.finishNode(child, "SUCCESS", null, null));
        assertDoesNotThrow(session::markFirstToken);
        assertDoesNotThrow(() -> session.finish("SUCCESS", null, null));
        assertTrue(session.isFinished());
    }

    /** 内存版 Mapper，用于验证记录器的写入顺序与容错。 */
    private static final class FakeMapper implements RagTraceMapper {
        final List<RunInsert> runs = new ArrayList<>();
        final Map<String, NodeInsert> nodes = new LinkedHashMap<>();
        final Map<String, String> finishedNodes = new LinkedHashMap<>();
        String finishedRunExtra;
        String finishedRunStatus;
        int finishRunCalls;
        boolean explode;

        @Override
        public int insertRun(RunInsert run) {
            if (explode) throw new IllegalStateException("db down");
            runs.add(run);
            return 1;
        }

        @Override
        public int finishRun(String id, String status, String errorMessage, LocalDateTime endTime,
                             Long durationMs, String extraData) {
            finishRunCalls++;
            if (explode) throw new IllegalStateException("db down");
            finishedRunExtra = extraData;
            finishedRunStatus = status;
            return 1;
        }

        @Override
        public int insertNode(NodeInsert node) {
            if (explode) throw new IllegalStateException("db down");
            nodes.put(node.id(), node);
            return 1;
        }

        @Override
        public int finishNode(String id, String status, String errorMessage, LocalDateTime endTime,
                              Long durationMs, String extraData) {
            if (explode) throw new IllegalStateException("db down");
            finishedNodes.put(id, extraData);
            return 1;
        }

        @Override
        public long countRuns(String traceId, String conversationId, String taskId, String status) {
            return runs.size();
        }

        @Override
        public List<RunRow> selectRunPage(String traceId, String conversationId, String taskId,
                                          String status, int limit, int offset) {
            return List.of(runRow());
        }

        @Override
        public RunRow selectRunByTraceId(String traceId) {
            return runRow();
        }

        @Override
        public List<NodeRow> selectNodesByTraceId(String traceId) {
            return List.of();
        }

        private RunRow runRow() {
            RunInsert run = runs.get(0);
            return new RunRow(run.traceId(), run.traceName(), run.entryMethod(), run.conversationId(),
                    run.taskId(), run.userId(), finishedRunStatus, null, run.startTime(),
                    LocalDateTime.now(), 12L, finishedRunExtra, run.userId());
        }
    }
}
