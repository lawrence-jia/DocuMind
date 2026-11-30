package com.documind.rag.attachment;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.exceptions.ClientException;
import com.documind.identity.dao.mapper.UserMapper;
import com.documind.kb.dao.mapper.*;
import com.documind.rag.dao.entity.ConversationDO;
import com.documind.rag.dao.mapper.*;
import com.documind.repository.resource.*;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ResourceAccessService {
    private final ResourceCatalog resources;
    private final UserMapper users;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeBaseMapper bases;
    private final ChatAttachmentMapper attachments;
    private final ChatMessageMapper messages;
    private final ConversationMapper conversations;

    public StoredResource require(String userId, String reference) {
        var user = users.selectById(userId);
        if (user == null) throw new ClientException("资源不存在或无权访问");
        var resource = resources.require(reference);
        boolean admin = "admin".equals(user.getRole());
        for (var binding : resources.bindings(reference))
            if (allowed(userId, admin, binding)) return resource;
        throw new ClientException("资源不存在或无权访问");
    }

    private boolean allowed(String userId, boolean admin, ResourceMapper.Binding binding) {
        return switch (binding.ownerType()) {
            case "knowledge_document" -> {
                var document = documents.selectById(binding.ownerId());
                var base = document == null ? null : bases.selectById(document.getKbId());
                // Current product KBs are shared with authenticated users; chat resources remain
                // private.
                yield base != null
                        && document != null
                        && (admin
                                || Integer.valueOf(1).equals(document.getEnabled())
                                        && "ready".equals(base.getInitStatus()));
            }
            case "temporary_document" -> {
                var attachment = attachments.find(binding.ownerId());
                yield attachment != null
                        && attachment.getUserId().equals(userId)
                        && !Set.of("expired", "deleted").contains(attachment.getStatus())
                        && (attachment.getExpiresAt() == null
                                || attachment.getExpiresAt().after(new Date()))
                        && (attachment.getConversationId() == null
                                || liveConversation(userId, attachment.getConversationId()));
            }
            case "message" -> {
                var message = messages.selectById(binding.ownerId());
                yield message != null
                        && userId.equals(message.getUserId())
                        && liveConversation(userId, message.getConversationId());
            }
            default -> false;
        };
    }

    private boolean liveConversation(String user, String id) {
        return conversations.selectOne(
                        Wrappers.lambdaQuery(ConversationDO.class)
                                .eq(ConversationDO::getUserId, user)
                                .eq(ConversationDO::getConversationId, id))
                != null;
    }
}
