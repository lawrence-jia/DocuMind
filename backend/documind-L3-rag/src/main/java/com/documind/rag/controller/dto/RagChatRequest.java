package com.documind.rag.controller.dto;

import jakarta.validation.constraints.*;
import java.util.List;
import org.hibernate.validator.constraints.CodePointLength;

/**
 * 前端提交的 RAG 问答请求。
 * 知识库检索范围由用户指定。未选库时须上传附件或开启直接对话。
 *
 * @param question 用户提出的问题，必填，最多 2000 个 Unicode 字符。
 * @param kbIds 用户选择的知识库 ID，最多六个。
 * @param conversationId 要继续的会话 ID；新建会话时可不传，由会话任务服务校验归属。
 * @param attachmentIds 本轮使用的聊天附件 ID。
 * @param directChat 是否跳过知识库检索。直接对话时 kbIds 必须为空。
 * @param requestId 客户端为本次请求生成的标识；会话任务服务以用户和此 ID 去重，重试须保留原始请求内容。
 */
public record RagChatRequest(
        @NotBlank @CodePointLength(max = 2000) String question,
        @NotNull @Size(max = 6) List<@NotBlank @Size(max = 20) String> kbIds,
        @Size(max = 20) String conversationId,
        @NotBlank @Size(max = 64) String requestId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        @Size(max=5) List<@NotBlank @Size(max=20) String> attachmentIds,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean directChat) {
    public RagChatRequest(String question,List<String> kbIds,String conversationId,String requestId){this(question,kbIds,conversationId,requestId,List.of(),null);}
    public RagChatRequest(String question, List<String> kbIds, String conversationId,
                          String requestId, List<String> attachmentIds) {
        this(question, kbIds, conversationId, requestId, attachmentIds, null);
    }

    public RagChatRequest {
        attachmentIds = attachmentIds == null ? List.of() : List.copyOf(attachmentIds);
        directChat = Boolean.TRUE.equals(directChat) ? Boolean.TRUE : null;
    }
}
