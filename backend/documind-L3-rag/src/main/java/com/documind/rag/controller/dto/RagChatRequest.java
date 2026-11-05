package com.documind.rag.controller.dto;

import jakarta.validation.constraints.*;
import java.util.List;
import org.hibernate.validator.constraints.CodePointLength;

/**
 * 前端提交的 RAG 问答请求。
 * 第一轮保留显式单知识库，也支持空选择的自动意图路由；跨库按排名融合。
 *
 * @param question 用户提出的问题，必填，最多 2000 个 Unicode 字符。
 * @param kbIds 本次检索使用的知识库 ID；空列表表示自动路由；非空时只能选择一个知识库。
 * @param conversationId 要继续的会话 ID；新建会话时可不传，由会话任务服务校验归属。
 * @param requestId 客户端为本次请求生成的标识；会话任务服务以用户和此 ID 去重，重试须保留原始请求内容。
 */
public record RagChatRequest(
        @NotBlank @CodePointLength(max = 2000) String question,
        @NotNull @Size(max = 1) List<@NotBlank @Size(max = 20) String> kbIds,
        @Size(max = 20) String conversationId,
        @NotBlank @Size(max = 64) String requestId) { }
