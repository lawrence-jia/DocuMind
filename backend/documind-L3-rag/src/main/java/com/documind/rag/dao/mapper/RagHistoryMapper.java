package com.documind.rag.dao.mapper;

import lombok.RequiredArgsConstructor;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_CHAT_TASK;
import static com.documind.jooq.Tables.T_CONVERSATION;
import static com.documind.jooq.Tables.T_CONVERSATION_SUMMARY;
import static com.documind.jooq.Tables.T_MESSAGE;

@Repository
@RequiredArgsConstructor
public class RagHistoryMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public boolean hasRunningTask(TaskScope scope) {
        var t = T_CHAT_TASK.as("t");
        var c = T_CONVERSATION.as("c");
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(t)
                        .join(c).on(c.CONVERSATION_ID.eq(t.CONVERSATION_ID).and(c.USER_ID.eq(t.USER_ID)))
                        .where(t.ID.eq(scope.taskId()))
                        .and(t.USER_ID.eq(scope.userId()))
                        .and(t.CONVERSATION_ID.eq(scope.conversationId()))
                        .and(t.STATUS.eq("RUNNING"))
                        .and(c.DELETED.eq(NOT_DELETED)));
    }

    public boolean hasTask(TaskScope scope) {
        var t = T_CHAT_TASK.as("t");
        var c = T_CONVERSATION.as("c");
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(t)
                        .join(c).on(c.CONVERSATION_ID.eq(t.CONVERSATION_ID).and(c.USER_ID.eq(t.USER_ID)))
                        .where(t.ID.eq(scope.taskId()))
                        .and(t.USER_ID.eq(scope.userId()))
                        .and(t.CONVERSATION_ID.eq(scope.conversationId()))
                        .and(t.STATUS.in("RUNNING", "SUCCESS"))
                        .and(c.DELETED.eq(NOT_DELETED)));
    }

    public SummaryRow selectSummary(TaskScope scope) {
        var s = T_CONVERSATION_SUMMARY.as("s");
        var t = T_CHAT_TASK.as("t");
        var c = T_CONVERSATION.as("c");
        return dsl.select(s.CONTENT, s.LAST_TASK_ID, s.VERSION)
                .from(s)
                .join(t).on(t.ID.eq(s.LAST_TASK_ID)
                        .and(t.USER_ID.eq(s.USER_ID))
                        .and(t.CONVERSATION_ID.eq(s.CONVERSATION_ID)))
                .join(c).on(c.USER_ID.eq(s.USER_ID)
                        .and(c.CONVERSATION_ID.eq(s.CONVERSATION_ID)))
                .where(s.USER_ID.eq(scope.userId()))
                .and(s.CONVERSATION_ID.eq(scope.conversationId()))
                .and(s.DELETED.eq(NOT_DELETED))
                .and(c.DELETED.eq(NOT_DELETED))
                .and(t.STATUS.eq("SUCCESS"))
                .fetchOne(r -> new SummaryRow(
                        r.get(s.CONTENT),
                        r.get(s.LAST_TASK_ID),
                        r.get(s.VERSION) == null ? 0L : r.get(s.VERSION)));
    }

    public List<TurnRow> selectTurns(TurnQuery query) {
        return fetchTurns(query, false);
    }

    public List<TurnRow> selectTurnsIncludingCurrent(TurnQuery query) {
        return fetchTurns(query, true);
    }

    private List<TurnRow> fetchTurns(TurnQuery query, boolean includeCurrent) {
        var t = T_CHAT_TASK.as("t");
        var q = T_MESSAGE.as("q");
        var a = T_MESSAGE.as("a");
        var cur = T_CHAT_TASK.as("current");
        var c = T_CONVERSATION.as("c");
        var x = T_CHAT_TASK.as("x");

        Condition curStatus = includeCurrent
                ? cur.STATUS.in("RUNNING", "SUCCESS")
                : cur.STATUS.eq("RUNNING");

        Condition bound = includeCurrent
                ? DSL.row(t.CREATE_TIME, t.ID).le(cur.CREATE_TIME, cur.ID)
                : DSL.row(t.CREATE_TIME, t.ID).lt(cur.CREATE_TIME, cur.ID);

        Condition cond = t.USER_ID.eq(query.scope().userId())
                .and(t.CONVERSATION_ID.eq(query.scope().conversationId()))
                .and(t.STATUS.eq("SUCCESS"))
                .and(q.CONTENT.ne(""))
                .and(a.CONTENT.ne(""))
                .and(bound);

        if (query.afterTaskId() != null) {
            cond = cond.and(DSL.condition(
                    "(t.create_time, t.id) > (SELECT x.create_time, x.id FROM t_chat_task x WHERE x.id = {0} AND x.user_id = t.user_id AND x.conversation_id = t.conversation_id)",
                    DSL.val(query.afterTaskId())));
        }
        if (query.beforeTaskId() != null) {
            cond = cond.and(DSL.condition(
                    "(t.create_time, t.id) < (SELECT x.create_time, x.id FROM t_chat_task x WHERE x.id = {0} AND x.user_id = t.user_id AND x.conversation_id = t.conversation_id)",
                    DSL.val(query.beforeTaskId())));
        }

        return dsl.select(t.ID, q.CONTENT.as("question"), a.CONTENT.as("answer"))
                .from(t)
                .join(q).on(q.ID.eq(t.USER_MESSAGE_ID)
                        .and(q.USER_ID.eq(t.USER_ID))
                        .and(q.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(q.DELETED.eq(NOT_DELETED))
                        .and(q.ROLE.eq("user")))
                .join(a).on(a.ID.eq(t.ASSISTANT_MESSAGE_ID)
                        .and(a.USER_ID.eq(t.USER_ID))
                        .and(a.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(a.DELETED.eq(NOT_DELETED))
                        .and(a.ROLE.eq("assistant")))
                .join(cur).on(cur.ID.eq(query.scope().taskId())
                        .and(cur.USER_ID.eq(t.USER_ID))
                        .and(cur.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(curStatus))
                .join(c).on(c.USER_ID.eq(t.USER_ID)
                        .and(c.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(c.DELETED.eq(NOT_DELETED)))
                .where(cond)
                .orderBy(query.ascending()
                        ? List.of(t.CREATE_TIME.asc(), t.ID.asc())
                        : List.of(t.CREATE_TIME.desc(), t.ID.desc()))
                .limit(query.limit())
                .fetch(r -> new TurnRow(
                        r.get(t.ID),
                        r.get("question", String.class),
                        r.get("answer", String.class)));
    }

    public String lockLiveConversation(TaskScope scope) {
        return dsl.select(T_CONVERSATION.ID)
                .from(T_CONVERSATION)
                .where(T_CONVERSATION.USER_ID.eq(scope.userId()))
                .and(T_CONVERSATION.CONVERSATION_ID.eq(scope.conversationId()))
                .and(T_CONVERSATION.DELETED.eq(NOT_DELETED))
                .forUpdate()
                .fetchOne(T_CONVERSATION.ID);
    }

    public String selectSummaryTarget(TaskScope scope, String throughTaskId) {
        var t = T_CHAT_TASK.as("t");
        var q = T_MESSAGE.as("q");
        var a = T_MESSAGE.as("a");
        var cur = T_CHAT_TASK.as("current");

        return dsl.select(t.ASSISTANT_MESSAGE_ID)
                .from(t)
                .join(q).on(q.ID.eq(t.USER_MESSAGE_ID)
                        .and(q.USER_ID.eq(t.USER_ID))
                        .and(q.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(q.DELETED.eq(NOT_DELETED))
                        .and(q.ROLE.eq("user")))
                .join(a).on(a.ID.eq(t.ASSISTANT_MESSAGE_ID)
                        .and(a.USER_ID.eq(t.USER_ID))
                        .and(a.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(a.DELETED.eq(NOT_DELETED))
                        .and(a.ROLE.eq("assistant")))
                .join(cur).on(cur.ID.eq(scope.taskId())
                        .and(cur.USER_ID.eq(t.USER_ID))
                        .and(cur.CONVERSATION_ID.eq(t.CONVERSATION_ID))
                        .and(cur.STATUS.in("RUNNING", "SUCCESS")))
                .where(t.ID.eq(throughTaskId))
                .and(t.USER_ID.eq(scope.userId()))
                .and(t.CONVERSATION_ID.eq(scope.conversationId()))
                .and(t.STATUS.eq("SUCCESS"))
                .and(q.CONTENT.ne(""))
                .and(a.CONTENT.ne(""))
                .and(DSL.row(t.CREATE_TIME, t.ID).le(cur.CREATE_TIME, cur.ID))
                .fetchOne(t.ASSISTANT_MESSAGE_ID);
    }

    public SummaryVersion lockSummary(TaskScope scope) {
        return dsl.select(T_CONVERSATION_SUMMARY.LAST_TASK_ID, T_CONVERSATION_SUMMARY.VERSION)
                .from(T_CONVERSATION_SUMMARY)
                .where(T_CONVERSATION_SUMMARY.USER_ID.eq(scope.userId()))
                .and(T_CONVERSATION_SUMMARY.CONVERSATION_ID.eq(scope.conversationId()))
                .and(T_CONVERSATION_SUMMARY.DELETED.eq(NOT_DELETED))
                .forUpdate()
                .fetchOne(r -> new SummaryVersion(
                        r.get(T_CONVERSATION_SUMMARY.LAST_TASK_ID),
                        r.get(T_CONVERSATION_SUMMARY.VERSION) == null ? 0L : r.get(T_CONVERSATION_SUMMARY.VERSION)));
    }

    public int insertSummary(SummaryWrite summary) {
        return dsl.insertInto(T_CONVERSATION_SUMMARY)
                .set(T_CONVERSATION_SUMMARY.ID, summary.id())
                .set(T_CONVERSATION_SUMMARY.CONVERSATION_ID, summary.scope().conversationId())
                .set(T_CONVERSATION_SUMMARY.USER_ID, summary.scope().userId())
                .set(T_CONVERSATION_SUMMARY.LAST_MESSAGE_ID, summary.messageId())
                .set(T_CONVERSATION_SUMMARY.LAST_TASK_ID, summary.throughTaskId())
                .set(T_CONVERSATION_SUMMARY.VERSION, 1L)
                .set(T_CONVERSATION_SUMMARY.CONTENT, summary.content())
                .set(T_CONVERSATION_SUMMARY.DELETED, NOT_DELETED)
                .execute();
    }

    public boolean isLaterTask(String oldTaskId, String newTaskId) {
        var oldT = T_CHAT_TASK.as("old");
        var nextT = T_CHAT_TASK.as("next");
        return dsl.fetchExists(
                dsl.selectOne()
                        .from(oldT)
                        .join(nextT).on(oldT.USER_ID.eq(nextT.USER_ID)
                                .and(oldT.CONVERSATION_ID.eq(nextT.CONVERSATION_ID)))
                        .where(oldT.ID.eq(oldTaskId))
                        .and(nextT.ID.eq(newTaskId))
                        .and(DSL.row(oldT.CREATE_TIME, oldT.ID).lt(nextT.CREATE_TIME, nextT.ID)));
    }

    public int updateSummary(SummaryWrite summary) {
        return dsl.update(T_CONVERSATION_SUMMARY)
                .set(T_CONVERSATION_SUMMARY.LAST_MESSAGE_ID, summary.messageId())
                .set(T_CONVERSATION_SUMMARY.LAST_TASK_ID, summary.throughTaskId())
                .set(T_CONVERSATION_SUMMARY.CONTENT, summary.content())
                .set(T_CONVERSATION_SUMMARY.VERSION, T_CONVERSATION_SUMMARY.VERSION.plus(1))
                .set(T_CONVERSATION_SUMMARY.UPDATE_TIME, LocalDateTime.now())
                .where(T_CONVERSATION_SUMMARY.USER_ID.eq(summary.scope().userId()))
                .and(T_CONVERSATION_SUMMARY.CONVERSATION_ID.eq(summary.scope().conversationId()))
                .and(T_CONVERSATION_SUMMARY.DELETED.eq(NOT_DELETED))
                .and(T_CONVERSATION_SUMMARY.VERSION.eq(summary.version()))
                .execute();
    }

    public record TaskScope(String userId, String conversationId, String taskId) { }

    public record TurnQuery(TaskScope scope, String afterTaskId, String beforeTaskId, boolean ascending, int limit) { }

    public record TurnRow(String taskId, String user, String assistant) { }

    public record SummaryRow(String content, String throughTaskId, long version) { }

    public record SummaryVersion(String throughTaskId, long version) { }

    public record SummaryWrite(TaskScope scope, String id, String messageId, String throughTaskId, String content, long version) { }
}
