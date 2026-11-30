package com.documind.rag.trace;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * RAG 链路追踪的持久化入口。
 *
 * <p>{@code t_rag_trace_node.trace_id} 仅 20 字符，因此 traceId / nodeId 统一使用
 * Hutool 雪花 ID（19 位），同时写入 run 与 node 表。
 */
public interface RagTraceMapper {

    int insertRun(RunInsert run);

    int finishRun(@Param("id") String id,
                  @Param("status") String status,
                  @Param("errorMessage") String errorMessage,
                  @Param("endTime") LocalDateTime endTime,
                  @Param("durationMs") Long durationMs,
                  @Param("extraData") String extraData);

    int insertNode(NodeInsert node);

    int finishNode(@Param("id") String id,
                   @Param("status") String status,
                   @Param("errorMessage") String errorMessage,
                   @Param("endTime") LocalDateTime endTime,
                   @Param("durationMs") Long durationMs,
                   @Param("extraData") String extraData);

    long countRuns(@Param("traceId") String traceId,
                   @Param("conversationId") String conversationId,
                   @Param("taskId") String taskId,
                   @Param("status") String status);

    List<RunRow> selectRunPage(@Param("traceId") String traceId,
                               @Param("conversationId") String conversationId,
                               @Param("taskId") String taskId,
                               @Param("status") String status,
                               @Param("limit") int limit,
                               @Param("offset") long offset);

    RunRow selectRunByTraceId(@Param("traceId") String traceId);

    List<NodeRow> selectNodesByTraceId(@Param("traceId") String traceId);

    record RunInsert(String id, String traceId, String traceName, String entryMethod,
                     String conversationId, String taskId, String userId, String status,
                     LocalDateTime startTime, String extraData) { }

    record NodeInsert(String id, String traceId, String nodeId, String parentNodeId, Integer depth,
                      String nodeType, String nodeName, String className, String methodName,
                      String status, LocalDateTime startTime, LocalDateTime endTime,
                      Long durationMs, String extraData) { }

    record RunRow(String traceId, String traceName, String entryMethod, String conversationId,
                  String taskId, String userId, String status, String errorMessage,
                  LocalDateTime startTime, LocalDateTime endTime, Long durationMs,
                  String extraData, String username) { }

    record NodeRow(String traceId, String nodeId, String parentNodeId, Integer depth,
                   String nodeType, String nodeName, String className, String methodName,
                   String status, String errorMessage, LocalDateTime startTime,
                   LocalDateTime endTime, Long durationMs, String extraData) { }
}
