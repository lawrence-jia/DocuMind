package com.documind.rag.service;

import com.documind.rag.dao.RagIds;
import cn.hutool.crypto.digest.DigestUtil;
import com.documind.foundation.exceptions.ClientException;
import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.config.RagChatProperties;
import com.documind.rag.controller.dto.RagChatRequest;
import com.documind.rag.dao.entity.*;
import com.documind.rag.dao.mapper.*;
import com.documind.rag.prompt.RagCitation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class ChatTaskService {
    @org.springframework.beans.factory.annotation.Value("${rag.cluster.enabled:false}")
    private boolean clustered;
    private final RagIds ragIds;
    private final ConversationMapper conversations;
    private final ChatMessageMapper messages;
    private final ChatTaskMapper tasks;
    private final KnowledgeBaseCatalog catalog;
    private final RagChatProperties properties;
    private final ObjectMapper json;
    private final Validator validator;
    private final com.documind.rag.attachment.ChatAttachmentService attachments;
    private final TransactionTemplate transactions;

    public ChatTaskService(ConversationMapper conversations, ChatMessageMapper messages, ChatTaskMapper tasks,
                           KnowledgeBaseCatalog catalog, RagChatProperties properties, ObjectMapper json,
                           Validator validator, PlatformTransactionManager transactionManager,
                           com.documind.rag.attachment.ChatAttachmentService attachments, RagIds ragIds) {
        this.ragIds = ragIds;
        this.conversations = conversations;
        this.messages = messages;
        this.tasks = tasks;
        this.catalog = catalog;
        this.properties = properties;
        this.json = json;
        this.validator = validator;
        this.attachments=attachments;
        transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Registration begin(String userId, RagChatRequest request) {
        var violations = validator.validate(request);
        if (!violations.isEmpty()) throw new ClientException(violations.iterator().next().getMessage());
        boolean directChat = Boolean.TRUE.equals(request.directChat());
        if (directChat && !request.kbIds().isEmpty())
            throw new ClientException("直接对话不能同时选择知识库");
        String fingerprint = DigestUtil.sha256Hex(encode(request));
        if (tasks.findRequest(userId, request.requestId()) != null)
            return transactions.execute(tx -> replay(userId, request.requestId(), fingerprint));
        if (!directChat && request.kbIds().isEmpty() && request.attachmentIds().isEmpty())
            throw new ClientException("请选择知识库，或切换到直接对话");
        request.kbIds().stream().distinct().forEach(catalog::requireReady);
        try {
            return transactions.execute(tx -> {
                if (tasks.findRequest(userId, request.requestId()) != null)
                    return replay(userId, request.requestId(), fingerprint);
                Date now = new Date();
                ConversationDO conversation;
                if (request.conversationId() == null) {
                    conversation = new ConversationDO();
                    conversation.setId(ragIds.nextId());
                    conversation.setConversationId(conversation.getId());
                    conversation.setUserId(userId);
                    String title = request.question().strip();
                    conversation.setTitle(title.substring(0, title.offsetByCodePoints(0,
                            Math.min(40, title.codePointCount(0, title.length())))));
                    conversation.setLastTime(now);
                    conversation.setCreateTime(now);
                    conversation.setUpdateTime(now);
                    conversation.setDeleted(0);
                    conversations.insert(conversation);
                } else {
                    conversation = requireConversation(userId, request.conversationId());
                }
                var question = newMessage(userId, conversation.getConversationId(), "user", request.question(), now);
                var answer = newMessage(userId, conversation.getConversationId(), "assistant", "", now);
                if(!request.attachmentIds().isEmpty()) {
                    var bound=attachments.bindMessage(userId,request.attachmentIds(),conversation.getConversationId(),question.getId());
                    question.setImages(encode(bound.stream().filter(a->a.kind().equals("image")).toList()));
                    question.setAttachments(encode(bound.stream().filter(a->a.kind().equals("document")).toList()));
                }
                messages.insert(question);
                messages.insert(answer);
                var task = new ChatTaskDO();
                task.setId(ragIds.nextId());
                task.setUserId(userId);
                task.setConversationId(conversation.getConversationId());
                task.setRequestId(request.requestId());
                task.setRequestFingerprint(fingerprint);
                task.setKbId(request.kbIds().size() == 1 ? request.kbIds().get(0) : null);
                task.setUserMessageId(question.getId());
                task.setAssistantMessageId(answer.getId());
                task.setStatus("RUNNING");
                task.setDeadlineAt(new Date(now.getTime() + properties.getTaskTimeoutSeconds() * 1000L));
                task.setCreateTime(now);
                task.setUpdateTime(now);
                tasks.insert(task);
                conversation.setLastTime(now);
                conversation.setUpdateTime(now);
                conversations.updateById(conversation);
                return registration(task, true);
            });
        } catch (DuplicateKeyException conflict) {
            // 新事务避开外层同步作用域中可能缓存的空查询结果。
            var existing = transactions.execute(tx -> tasks.findRequest(userId, request.requestId()) == null
                    ? null : replay(userId, request.requestId(), fingerprint));
            if (existing != null) return existing;
            for (Throwable cause = conflict; cause != null; cause = cause.getCause()) {
                if (cause instanceof PSQLException pg && pg.getServerErrorMessage() != null
                        && "uk_chat_task_running".equals(pg.getServerErrorMessage().getConstraint()))
                    throw new ClientException("该会话正在生成回答，请等待或停止后重试");
            }
            throw conflict;
        }
    }

    public Registration existing(String userId, RagChatRequest request) {
        var violations = validator.validate(request);
        if (!violations.isEmpty()) throw new ClientException(violations.iterator().next().getMessage());
        String fingerprint = DigestUtil.sha256Hex(encode(request));
        return transactions.execute(tx -> tasks.findRequest(userId, request.requestId()) == null
                ? null : replay(userId, request.requestId(), fingerprint));
    }

    public State state(String userId, String taskId) {
        var task = tasks.findOwned(userId, taskId);
        if (task == null) throw new ClientException("任务不存在或无权访问");
        return new State(task.getConversationId(), task.getId(), task.getAssistantMessageId(),
                task.getStatus(), task.getDeadlineAt().getTime());
    }

    public SnapshotView snapshot(String userId, String taskId) {
        var task = tasks.findOwned(userId, taskId);
        if (task == null) throw new ClientException("任务不存在或无权访问");
        if (conversations.findOwned(userId, task.getConversationId()) == null)
            throw new ClientException("会话不存在或无权访问");
        var message = messages.selectById(task.getAssistantMessageId());
        if (message == null || !userId.equals(message.getUserId())
                || !task.getConversationId().equals(message.getConversationId()) || !"assistant".equals(message.getRole()))
            throw new ClientException("回答不存在或无权访问");
        String content = message.getContent() == null ? "" : message.getContent();
        List<RagCitation> sources = decodeSources(message.getSources());
        return new SnapshotView(task.getConversationId(), task.getId(), task.getAssistantMessageId(),
                task.getStatus(), content, sources, task.getErrorMessage());
    }

    private List<RagCitation> decodeSources(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, json.getTypeFactory().constructCollectionType(List.class, RagCitation.class));
        } catch (JsonProcessingException ignored) {
            return List.of();
        }
    }

    public boolean complete(String userId, String taskId, String content, List<RagCitation> sources) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            var task = lockRunning(userId, taskId);
            if (task == null) return false;
            if (!task.getDeadlineAt().after(new Date())) {
                finishLocked(task, "FAILED", null, List.of(), Failure.TIMEOUT);
                return false;
            }
            return finishLocked(task, "SUCCESS", content, sources, null);
        }));
    }

    public boolean fail(String userId, String taskId, String partialContent, List<RagCitation> sources, Failure reason) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            var task = lockRunning(userId, taskId);
            return task != null && finishLocked(task, "FAILED", partialContent, sources, reason);
        }));
    }

    public boolean cancel(String userId, String taskId, String partialContent, List<RagCitation> sources) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            var task = lockRunning(userId, taskId);
            return task != null && finishLocked(task, "CANCELLED", partialContent, sources, null);
        }));
    }

    public Set<String> renew(Set<String> ids) {
        return tasks.renew(ids);
    }

    public List<ChatTaskDO> abandoned() {
        return tasks.abandoned();
    }

    public boolean recoverAbandoned(String userId, String taskId, String partial) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            var task = lockRunning(userId, taskId);
            return task != null && tasks.lockAbandoned(taskId)
                    && finishLocked(task, "FAILED", partial, List.of(), Failure.OWNER_LOST);
        }));
    }

    public int recoverExpired() {
        int recovered = 0;
        for (var candidate : tasks.expired()) {
            boolean changed = Boolean.TRUE.equals(transactions.execute(tx -> {
                var task = lockRunning(candidate.getUserId(), candidate.getId());
                return task != null && !task.getDeadlineAt().after(new Date())
                        && finishLocked(task, "FAILED", null, List.of(), Failure.TIMEOUT);
            }));
            if (changed) recovered++;
        }
        return recovered;
    }

    private Registration replay(String userId, String requestId, String fingerprint) {
        var task = tasks.findRequest(userId, requestId);
        if (!fingerprint.equals(task.getRequestFingerprint()))
            throw new ClientException("requestId 已用于其他问答请求");
        requireConversation(userId, task.getConversationId());
        return registration(tasks.findOwned(userId, task.getId()), false);
    }

    private ConversationDO requireConversation(String userId, String conversationId) {
        var conversation = conversations.lockOwned(userId, conversationId);
        if (conversation == null || !Integer.valueOf(0).equals(conversation.getDeleted()))
            throw new ClientException("会话不存在或无权访问");
        return conversation;
    }

    private ChatTaskDO lockRunning(String userId, String taskId) {
        var task = tasks.findOwned(userId, taskId);
        if (task == null) throw new ClientException("任务不存在或无权访问");
        var conversation = conversations.lockOwned(userId, task.getConversationId());
        if (!Integer.valueOf(0).equals(conversation.getDeleted())) return null;
        task = tasks.findOwned(userId, taskId);
        return "RUNNING".equals(task.getStatus()) ? task : null;
    }

    private boolean finishLocked(ChatTaskDO task, String status, String content, List<RagCitation> sources, Failure failure) {
        task.setStatus(status);
        task.setErrorCode(failure == null ? null : failure.name());
        task.setErrorMessage(failure == null ? null : failure.message);
        int updated = clustered && "SUCCESS".equals(status) ? tasks.finish(task, true) : tasks.finish(task);
        if (updated != 1) return false;
        if (content != null) {
            var answer = messages.selectById(task.getAssistantMessageId());
            answer.setContent(content);
            answer.setSources(encode(sources));
            answer.setUpdateTime(new Date());
            if (messages.updateById(answer) != 1) throw new IllegalStateException("回答消息未保存");
        }
        Date now = new Date();
        if (conversations.touchLastTime(task.getUserId(), task.getConversationId(), now) != 1)
            throw new IllegalStateException("会话状态未保存");
        return true;
    }

    private ChatMessageDO newMessage(String userId, String conversationId, String role, String content, Date now) {
        var message = new ChatMessageDO();
        message.setId(ragIds.nextId());
        message.setUserId(userId);
        message.setConversationId(conversationId);
        message.setRole(role);
        message.setContent(content);
        message.setSources("[]");
        message.setImages("[]");message.setAttachments("[]");
        message.setCreateTime(now);
        message.setUpdateTime(now);
        message.setDeleted(0);
        return message;
    }

    private Registration registration(ChatTaskDO task, boolean created) {
        return new Registration(task.getConversationId(), task.getId(), task.getUserMessageId(),
                task.getAssistantMessageId(), task.getStatus(), created);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("问答数据编码失败", e);
        }
    }

    public record State(String conversationId, String taskId, String messageId, String status, long deadlineMillis) { }

    public record SnapshotView(String conversationId, String taskId, String messageId, String status,
                               String content, List<RagCitation> sources, String errorMessage) { }

    public record Registration(String conversationId, String taskId, String userMessageId, String messageId,
                               String status, boolean created) { }

    public enum Failure {
        OWNER_LOST("执行节点已离线，本轮生成已停止"), GENERATION_FAILED("模型生成失败"), TIMEOUT("任务超时或执行进程已退出"), DISCONNECTED("客户端已断开连接");
        private final String message;
        Failure(String message) { this.message = message; }
    }
}
