package com.documind.rag.trace;

import java.time.LocalDateTime;

/** 链路运行记录视图，字段与前端 {@code ragTraceService.ts} 保持一致。 */
public record RagTraceRunVO(String traceId,
                            String traceName,
                            String entryMethod,
                            String conversationId,
                            String taskId,
                            String userName,
                            String username,
                            String userId,
                            String status,
                            String errorMessage,
                            Long durationMs,
                            Long ttftMs,
                            String question,
                            LocalDateTime startTime,
                            LocalDateTime endTime) { }
