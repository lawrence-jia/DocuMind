package com.documind.rag.trace;

import java.time.LocalDateTime;

/** 链路节点视图，字段与前端 {@code ragTraceService.ts} 保持一致。 */
public record RagTraceNodeVO(String traceId,
                             String nodeId,
                             String parentNodeId,
                             Integer depth,
                             String nodeType,
                             String nodeName,
                             String className,
                             String methodName,
                             String status,
                             String errorMessage,
                             Long durationMs,
                             LocalDateTime startTime,
                             LocalDateTime endTime,
                             String extraData) { }
