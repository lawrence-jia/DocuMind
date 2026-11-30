package com.documind.rag.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.rag.dao.entity.ConversationDO;
import org.apache.ibatis.annotations.*;
import java.util.List;

public interface ConversationMapper extends BaseMapper<ConversationDO> {
    String CONVERSATION_COLUMNS = "id, conversation_id, user_id, title, last_time, create_time, update_time, deleted";

    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM t_conversation WHERE user_id=#{userId} AND conversation_id=#{conversationId} FOR UPDATE")
    ConversationDO lockOwned(@Param("userId") String userId, @Param("conversationId") String conversationId);

    @Update("UPDATE t_message_feedback SET deleted=1, update_time=CURRENT_TIMESTAMP WHERE user_id=#{userId} AND conversation_id=#{conversationId} AND deleted=0")
    int deleteFeedback(@Param("userId") String userId, @Param("conversationId") String conversationId);

    @Update("UPDATE t_conversation_summary SET deleted=1, update_time=CURRENT_TIMESTAMP WHERE user_id=#{userId} AND conversation_id=#{conversationId} AND deleted=0")
    int deleteSummary(@Param("userId") String userId, @Param("conversationId") String conversationId);

    @Select("SELECT " + CONVERSATION_COLUMNS + " FROM t_conversation WHERE user_id=#{userId} AND deleted=0 " +
            "ORDER BY last_time DESC NULLS LAST, conversation_id DESC LIMIT #{limit} OFFSET #{offset}")
    List<ConversationDO> listOwned(@Param("userId") String userId, @Param("limit") int limit, @Param("offset") int offset);
}
