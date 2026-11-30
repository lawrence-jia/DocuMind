/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.documind.rag.service.impl;

import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.documind.foundation.context.UserContext;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.mq.producer.MessageQueueProducer;
import com.documind.rag.controller.request.MessageFeedbackRequest;
import com.documind.rag.dao.entity.*;
import com.documind.rag.dao.mapper.*;
import com.documind.rag.mq.event.MessageFeedbackEvent;
import com.documind.rag.service.MessageFeedbackService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class MessageFeedbackServiceImpl implements MessageFeedbackService {
    private final MessageFeedbackMapper feedbackMapper;
    private final ChatMessageMapper messages;
    private final ConversationMapper conversations;
    private final ChatTaskMapper tasks;
    private final MessageQueueProducer producer;
    @Value("message-feedback_topic${unique-name:}") private String topic;

    @Override public void submitFeedbackAsync(String messageId, MessageFeedbackRequest request) {
        validate(request);
        String userId = UserContext.requireUser().getUserId();
        requireMessage(messageId, userId);
        producer.send(topic, userId + ":" + messageId, "消息反馈", event(messageId, userId, request));
    }
    @Override public void cancelFeedbackAsync(String messageId) {
        String userId = UserContext.requireUser().getUserId();
        requireMessage(messageId, userId);
        producer.send(topic, userId + ":" + messageId, "取消消息反馈", event(messageId, userId, null));
    }
    private MessageFeedbackEvent event(String messageId, String userId, MessageFeedbackRequest request) {
        return MessageFeedbackEvent.builder().messageId(messageId).userId(userId)
            .eventVersion(IdUtil.getSnowflakeNextId()).submitTime(System.currentTimeMillis())
            .cancelled(request == null).vote(request == null ? null : request.getVote())
            .reason(request == null ? null : request.getReason()).comment(request == null ? null : request.getComment()).build();
    }
    private void validate(MessageFeedbackRequest r) {
        if (r == null || r.getVote() == null || (r.getVote() != 1 && r.getVote() != -1)) throw new ClientException("反馈值必须为 1 或 -1");
        if ((r.getReason() != null && r.getReason().length() > 255) || (r.getComment() != null && r.getComment().length() > 1024)) throw new ClientException("反馈原因或评论过长");
    }
    private ChatMessageDO requireMessage(String id, String userId) {
        var message = messages.selectById(id);
        if (message == null || !userId.equals(message.getUserId()) || !"assistant".equals(message.getRole())) throw new ClientException("消息不存在或无权反馈");
        var conversation = conversations.selectOne(Wrappers.lambdaQuery(ConversationDO.class)
            .eq(ConversationDO::getConversationId, message.getConversationId()).eq(ConversationDO::getUserId, userId));
        var task = tasks.selectOne(Wrappers.lambdaQuery(ChatTaskDO.class).eq(ChatTaskDO::getAssistantMessageId, id).eq(ChatTaskDO::getUserId, userId));
        if (conversation == null || task == null || !"SUCCESS".equals(task.getStatus())) throw new ClientException("仅支持已完成的助手回答");
        return message;
    }
    @Override @Transactional public void submitFeedback(String id, MessageFeedbackRequest request) {
        validate(request);
        submitFeedbackByEvent(event(id, UserContext.requireUser().getUserId(), request));
    }
    @Override @Transactional public void submitFeedbackByEvent(MessageFeedbackEvent event) {
        // 与删除共用会话行锁；已删除事件直接丢弃，不让消费者无限重试。
        var message = messages.selectById(event.getMessageId());
        if (message == null || !Objects.equals(message.getUserId(), event.getUserId())) return;
        var conversation = conversations.lockOwned(event.getUserId(), message.getConversationId());
        if (conversation == null || !Integer.valueOf(0).equals(conversation.getDeleted())) return;
        requireMessage(event.getMessageId(), event.getUserId());
        if (!event.isCancelled()) {
            var request = new MessageFeedbackRequest(); request.setVote(event.getVote()); request.setReason(event.getReason()); request.setComment(event.getComment()); validate(request);
        }
        var now = new Date();
        var feedback = MessageFeedbackDO.builder().id(IdUtil.getSnowflakeNextIdStr()).messageId(event.getMessageId())
            .userId(event.getUserId()).conversationId(message.getConversationId()).vote(event.getVote())
            .reason(event.getReason()).comment(event.getComment()).createTime(now).updateTime(now).eventVersion(event.getEventVersion()).build();
        if (event.isCancelled()) feedbackMapper.upsertCancelledFeedback(feedback); else feedbackMapper.upsertActiveFeedback(feedback);
    }
    @Override public Map<String,Integer> getUserVotes(String userId, List<String> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        return feedbackMapper.selectList(Wrappers.lambdaQuery(MessageFeedbackDO.class).eq(MessageFeedbackDO::getUserId,userId).eq(MessageFeedbackDO::getDeleted,0).in(MessageFeedbackDO::getMessageId,ids)).stream()
            .collect(Collectors.toMap(MessageFeedbackDO::getMessageId,MessageFeedbackDO::getVote));
    }
}
