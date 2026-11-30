package com.documind.rag.trace;

import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 管理端链路追踪查询服务。 */
@Service
public class RagTraceQueryService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };

    private final RagTraceMapper mapper;
    private final ObjectMapper json;

    public RagTraceQueryService(RagTraceMapper mapper, ObjectMapper json) {
        this.mapper = mapper;
        this.json = json;
    }

    public PageResult<RagTraceRunVO> pageRuns(int current, int size, String traceId,
                                              String conversationId, String taskId, String status) {
        int safeCurrent = Math.max(1, current);
        int safeSize = Math.max(1, Math.min(size, 100));
        String safeTraceId = trimToNull(traceId);
        String safeConversationId = trimToNull(conversationId);
        String safeTaskId = trimToNull(taskId);
        String safeStatus = trimToNull(status);

        long total = mapper.countRuns(safeTraceId, safeConversationId, safeTaskId, safeStatus);
        long offset = (safeCurrent - 1L) * safeSize;
        List<RagTraceRunVO> records = offset >= total ? List.of() : mapper
                .selectRunPage(safeTraceId, safeConversationId, safeTaskId, safeStatus, safeSize, offset)
                .stream().map(this::toRunVO).toList();
        int pages = (int) ((total + safeSize - 1) / safeSize);
        return new PageResult<>(records, total, safeSize, safeCurrent, pages);
    }

    public RagTraceDetailVO detail(String traceId) {
        String safeTraceId = trimToNull(traceId);
        RagTraceMapper.RunRow run = safeTraceId == null ? null : mapper.selectRunByTraceId(safeTraceId);
        if (run == null) throw new ClientException("链路记录不存在");
        return new RagTraceDetailVO(toRunVO(run), nodes(safeTraceId));
    }

    public List<RagTraceNodeVO> nodes(String traceId) {
        String safeTraceId = trimToNull(traceId);
        if (safeTraceId == null) return List.of();
        return mapper.selectNodesByTraceId(safeTraceId).stream().map(this::toNodeVO).toList();
    }

    private RagTraceRunVO toRunVO(RagTraceMapper.RunRow run) {
        Map<String, Object> extra = parseExtra(run.extraData());
        String question = extra.get("question") instanceof String value ? value : null;
        Long ttftMs = extra.get("ttftMs") instanceof Number value ? value.longValue() : null;
        return new RagTraceRunVO(run.traceId(), run.traceName(), run.entryMethod(), run.conversationId(),
                run.taskId(), run.username(), run.username(), run.userId(), run.status(), run.errorMessage(),
                run.durationMs(), ttftMs, question, run.startTime(), run.endTime());
    }

    private RagTraceNodeVO toNodeVO(RagTraceMapper.NodeRow node) {
        return new RagTraceNodeVO(node.traceId(), node.nodeId(), node.parentNodeId(), node.depth(),
                node.nodeType(), node.nodeName(), node.className(), node.methodName(), node.status(),
                node.errorMessage(), node.durationMs(), node.startTime(), node.endTime(), node.extraData());
    }

    private Map<String, Object> parseExtra(String data) {
        if (data == null || data.isBlank()) return Map.of();
        try {
            Map<String, Object> parsed = json.readValue(data, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
