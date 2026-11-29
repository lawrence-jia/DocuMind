package com.documind.rag.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.rag.dao.entity.*;
import org.apache.ibatis.annotations.*;
import java.util.List;

public interface ChatMessageMapper extends BaseMapper<ChatMessageDO> {
    @Select("SELECT m.id, m.conversation_id, m.user_id, m.role, m.content, m.thinking_content, m.thinking_duration, " +
            "m.sources, m.images, m.attachments, m.create_time, m.update_time, m.deleted, t.id AS task_id, t.status, t.error_code, t.error_message, f.vote " +
            "FROM t_message m LEFT JOIN t_chat_task t ON t.assistant_message_id=m.id AND t.user_id=m.user_id " +
            "AND t.conversation_id=m.conversation_id " +
            "LEFT JOIN t_message_feedback f ON f.message_id=m.id AND f.user_id=m.user_id AND f.deleted=0 " +
            "WHERE m.user_id=#{userId} AND m.conversation_id=#{conversationId} AND m.deleted=0 " +
            "ORDER BY m.create_time DESC, m.id DESC LIMIT #{limit} OFFSET #{offset}")
    List<ChatMessageRow> history(@Param("userId") String userId, @Param("conversationId") String conversationId,
                               @Param("limit") int limit, @Param("offset") int offset);
}
