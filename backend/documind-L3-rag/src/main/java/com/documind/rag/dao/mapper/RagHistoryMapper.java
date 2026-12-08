package com.documind.rag.dao.mapper;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface RagHistoryMapper {
    boolean hasRunningTask(TaskScope scope);

    boolean hasTask(TaskScope scope);

    SummaryRow selectSummary(TaskScope scope);

    List<TurnRow> selectTurns(TurnQuery query);

    List<TurnRow> selectTurnsIncludingCurrent(TurnQuery query);

    String lockLiveConversation(TaskScope scope);

    String selectSummaryTarget(@Param("scope") TaskScope scope, @Param("throughTaskId") String throughTaskId);

    SummaryVersion lockSummary(TaskScope scope);

    int insertSummary(SummaryWrite summary);

    boolean isLaterTask(@Param("oldTaskId") String oldTaskId, @Param("newTaskId") String newTaskId);

    int updateSummary(SummaryWrite summary);

    record TaskScope(String userId, String conversationId, String taskId) { }

    record TurnQuery(TaskScope scope, String afterTaskId, String beforeTaskId, boolean ascending, int limit) { }

    record TurnRow(String taskId, String user, String assistant) { }

    record SummaryRow(String content, String throughTaskId, long version) { }

    record SummaryVersion(String throughTaskId, long version) { }

    record SummaryWrite(TaskScope scope, String id, String messageId, String throughTaskId, String content, long version) { }
}
