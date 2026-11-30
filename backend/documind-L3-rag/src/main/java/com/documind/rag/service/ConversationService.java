package com.documind.rag.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.rag.controller.vo.*;
import com.documind.rag.dao.entity.*;
import com.documind.rag.dao.mapper.*;
import com.documind.rag.prompt.RagCitation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ConversationService {
    private final ConversationMapper conversations;
    private final ChatMessageMapper messages;
    private final ChatTaskMapper tasks;
    private final ObjectMapper json;
    private final com.documind.rag.attachment.ChatAttachmentService attachments;

    public List<ConversationVO> list(String userId, int page, int size) {
        return conversations.listOwned(userId, size, (page - 1) * size).stream()
                .map(c -> new ConversationVO(c.getConversationId(), c.getTitle(), c.getLastTime())).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ConversationMessageVO> history(String userId, String conversationId, int page, int size) {
        requireOwned(userId, conversationId);
        var rows = messages.history(userId, conversationId, size, (page - 1) * size);
        Collections.reverse(rows);
        return rows.stream().map(this::toMessage).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public void rename(String userId, String conversationId, String title) {
        var conversation = lockOwned(userId, conversationId);
        String normalized = title.strip();
        if (normalized.isBlank() || normalized.codePointCount(0, normalized.length()) > 128)
            throw new ClientException("会话标题不能为空且不能超过 128 字符");
        conversation.setTitle(normalized);
        conversation.setUpdateTime(new Date());
        conversations.updateById(conversation);
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(String userId, String conversationId) {
        var conversation = lockOwned(userId, conversationId);
        // 与提交、完成共用会话锁；先终止任务，迟到的完成回调不能恢复已删历史。
        tasks.cancelConversation(userId, conversationId);
        attachments.deleteConversation(userId,conversationId);
        conversations.deleteSummary(userId, conversationId);
        conversations.deleteFeedback(userId, conversationId);
        messages.delete(Wrappers.lambdaQuery(ChatMessageDO.class)
                .eq(ChatMessageDO::getUserId, userId).eq(ChatMessageDO::getConversationId, conversationId));
        conversations.deleteById(conversation.getId());
    }

    private ConversationDO requireOwned(String userId, String conversationId) {
        var conversation = conversations.selectOne(Wrappers.lambdaQuery(ConversationDO.class)
                .eq(ConversationDO::getUserId, userId).eq(ConversationDO::getConversationId, conversationId));
        if (conversation == null) throw new ClientException("会话不存在或无权访问");
        return conversation;
    }

    private ConversationDO lockOwned(String userId, String conversationId) {
        var conversation = conversations.lockOwned(userId, conversationId);
        if (conversation == null || !Integer.valueOf(0).equals(conversation.getDeleted()))
            throw new ClientException("会话不存在或无权访问");
        return conversation;
    }

    private List<com.documind.rag.attachment.AttachmentView> decodeAttachments(String value) throws JsonProcessingException {
        if(value==null)return List.of();
        return json.readValue(value,new TypeReference<List<com.documind.rag.attachment.AttachmentView>>(){});
    }
    private ConversationMessageVO toMessage(ChatMessageRow row) {
        try {
            List<RagCitation> sources = json.readValue(row.getSources(), new TypeReference<>() { });
            return new ConversationMessageVO(row.getId(), row.getConversationId(), row.getRole(), row.getContent(),
                    row.getThinkingContent(), row.getThinkingDuration(), row.getCreateTime(), row.getVote(),
                    sources, row.getTaskId(), row.getStatus(), row.getErrorCode(), row.getErrorMessage(),decodeAttachments(row.getImages()),decodeAttachments(row.getAttachments()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("引用快照格式错误", e);
        }
    }
}
