package com.documind.rag.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.rag.dao.entity.ChatTaskDO;
import org.apache.ibatis.annotations.*;
import java.util.List;

public interface ChatTaskMapper extends BaseMapper<ChatTaskDO> {
    String TASK_COLUMNS = "id, user_id, conversation_id, request_id, request_fingerprint, kb_id, user_message_id, " +
            "assistant_message_id, status, error_code, error_message, deadline_at, finished_at, create_time, update_time";

    @Select("SELECT " + TASK_COLUMNS + " FROM t_chat_task WHERE user_id=#{userId} AND request_id=#{requestId}")
    ChatTaskDO findRequest(@Param("userId") String userId, @Param("requestId") String requestId);

    @Select("SELECT " + TASK_COLUMNS + " FROM t_chat_task WHERE user_id=#{userId} AND id=#{taskId}")
    ChatTaskDO findOwned(@Param("userId") String userId, @Param("taskId") String taskId);

    @Select("SELECT " + TASK_COLUMNS + " FROM t_chat_task WHERE status='RUNNING' AND deadline_at<=clock_timestamp() " +
            "ORDER BY deadline_at, id LIMIT 200")
    List<ChatTaskDO> expired();

    @Update("UPDATE t_chat_task SET status=#{status}, error_code=#{errorCode}, error_message=#{errorMessage}, " +
            "finished_at=clock_timestamp(), update_time=clock_timestamp() " +
            "WHERE id=#{id} AND user_id=#{userId} AND status='RUNNING' " +
            "AND (#{status}<>'SUCCESS' OR deadline_at>clock_timestamp())")
    int finish(ChatTaskDO task);

    @Update("UPDATE t_chat_task SET status='CANCELLED', error_code='CONVERSATION_DELETED', " +
            "error_message='会话已删除', finished_at=clock_timestamp(), update_time=clock_timestamp() " +
            "WHERE user_id=#{userId} AND conversation_id=#{conversationId} AND status='RUNNING'")
    int cancelConversation(@Param("userId") String userId, @Param("conversationId") String conversationId);
}
