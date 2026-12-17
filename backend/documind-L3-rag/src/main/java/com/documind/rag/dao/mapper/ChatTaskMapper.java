package com.documind.rag.dao.mapper;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TChatTaskRecord;
import com.documind.rag.dao.entity.ChatTaskDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_CHAT_TASK;

@Repository
@RequiredArgsConstructor
public class ChatTaskMapper {

    private final DSLContext dsl;

    public int insert(ChatTaskDO t) {
        java.util.Objects.requireNonNull(t.getId(), "ID must be assigned before insert");
        LocalDateTime now = LocalDateTime.now();
        if (t.getCreateTime() == null) {
            t.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (t.getUpdateTime() == null) {
            t.setUpdateTime(JooqPgSupport.toDate(now));
        }
        return dsl.insertInto(T_CHAT_TASK)
                .set(T_CHAT_TASK.ID, t.getId())
                .set(T_CHAT_TASK.USER_ID, t.getUserId())
                .set(T_CHAT_TASK.CONVERSATION_ID, t.getConversationId())
                .set(T_CHAT_TASK.REQUEST_ID, t.getRequestId())
                .set(T_CHAT_TASK.REQUEST_FINGERPRINT, t.getRequestFingerprint())
                .set(T_CHAT_TASK.KB_ID, t.getKbId())
                .set(T_CHAT_TASK.USER_MESSAGE_ID, t.getUserMessageId())
                .set(T_CHAT_TASK.ASSISTANT_MESSAGE_ID, t.getAssistantMessageId())
                .set(T_CHAT_TASK.STATUS, t.getStatus())
                .set(T_CHAT_TASK.ERROR_CODE, t.getErrorCode())
                .set(T_CHAT_TASK.ERROR_MESSAGE, t.getErrorMessage())
                .set(T_CHAT_TASK.DEADLINE_AT, JooqPgSupport.toLocalDateTime(t.getDeadlineAt()))
                .set(T_CHAT_TASK.FINISHED_AT, JooqPgSupport.toLocalDateTime(t.getFinishedAt()))
                .set(T_CHAT_TASK.CREATE_TIME, JooqPgSupport.toLocalDateTime(t.getCreateTime()))
                .set(T_CHAT_TASK.UPDATE_TIME, DSL.currentLocalDateTime())
                .execute();
    }

    public ChatTaskDO findRequest(String userId, String requestId) {
        return dsl.selectFrom(T_CHAT_TASK)
                .where(T_CHAT_TASK.USER_ID.eq(userId))
                .and(T_CHAT_TASK.REQUEST_ID.eq(requestId))
                .fetchOne(this::toDO);
    }

    public ChatTaskDO findOwned(String userId, String taskId) {
        return dsl.selectFrom(T_CHAT_TASK)
                .where(T_CHAT_TASK.USER_ID.eq(userId))
                .and(T_CHAT_TASK.ID.eq(taskId))
                .fetchOne(this::toDO);
    }

    public ChatTaskDO findByAssistantMessage(String assistantMessageId, String userId) {
        return dsl.selectFrom(T_CHAT_TASK)
                .where(T_CHAT_TASK.ASSISTANT_MESSAGE_ID.eq(assistantMessageId))
                .and(T_CHAT_TASK.USER_ID.eq(userId))
                .fetchOne(this::toDO);
    }

    public List<ChatTaskDO> expired() {
        return dsl.selectFrom(T_CHAT_TASK)
                .where(T_CHAT_TASK.STATUS.eq("RUNNING"))
                .and(DSL.condition("{0} <= clock_timestamp()", T_CHAT_TASK.DEADLINE_AT))
                .orderBy(T_CHAT_TASK.DEADLINE_AT, T_CHAT_TASK.ID)
                .limit(200)
                .fetch(this::toDO);
    }

    // Only the JVM that inserted the task renews it. Tasks never migrate or restart generation.
    private static final org.jooq.Condition STALE =
            DSL.condition("{0} <= localtimestamp - interval '15 seconds'", T_CHAT_TASK.UPDATE_TIME);

    public java.util.Set<String> renew(java.util.Set<String> ids) {
        if (ids.isEmpty()) return java.util.Set.of();
        return dsl.update(T_CHAT_TASK)
                .set(T_CHAT_TASK.UPDATE_TIME, DSL.currentLocalDateTime())
                .where(T_CHAT_TASK.ID.in(ids)).and(T_CHAT_TASK.STATUS.eq("RUNNING"))
                .and(STALE.not())
                .returningResult(T_CHAT_TASK.ID).fetchSet(T_CHAT_TASK.ID);
    }

    public List<ChatTaskDO> abandoned() {
        return dsl.selectFrom(T_CHAT_TASK).where(T_CHAT_TASK.STATUS.eq("RUNNING")).and(STALE)
                .orderBy(T_CHAT_TASK.UPDATE_TIME).limit(200).fetch(this::toDO);
    }

    public boolean lockAbandoned(String id) {
        return dsl.select(T_CHAT_TASK.ID).from(T_CHAT_TASK)
                .where(T_CHAT_TASK.ID.eq(id)).and(T_CHAT_TASK.STATUS.eq("RUNNING")).and(STALE)
                .forUpdate().fetchOne() != null;
    }

    public int finish(ChatTaskDO task) {
        return finish(task, false);
    }

    public int finish(ChatTaskDO task, boolean requireLiveLease) {
        var clockNow = DSL.field("clock_timestamp()", LocalDateTime.class);
        return dsl.update(T_CHAT_TASK)
                .set(T_CHAT_TASK.STATUS, task.getStatus())
                .set(T_CHAT_TASK.ERROR_CODE, task.getErrorCode())
                .set(T_CHAT_TASK.ERROR_MESSAGE, task.getErrorMessage())
                .set(T_CHAT_TASK.FINISHED_AT, clockNow)
                .set(T_CHAT_TASK.UPDATE_TIME, clockNow)
                .where(T_CHAT_TASK.ID.eq(task.getId()))
                .and(T_CHAT_TASK.USER_ID.eq(task.getUserId()))
                .and(T_CHAT_TASK.STATUS.eq("RUNNING"))
                .and(requireLiveLease ? STALE.not() : DSL.noCondition())
                .and(DSL.val(task.getStatus()).ne("SUCCESS")
                        .or(DSL.condition("{0} > clock_timestamp()", T_CHAT_TASK.DEADLINE_AT)))
                .execute();
    }

    public int cancelConversation(String userId, String conversationId) {
        var clockNow = DSL.field("clock_timestamp()", LocalDateTime.class);
        return dsl.update(T_CHAT_TASK)
                .set(T_CHAT_TASK.STATUS, "CANCELLED")
                .set(T_CHAT_TASK.ERROR_CODE, "CONVERSATION_DELETED")
                .set(T_CHAT_TASK.ERROR_MESSAGE, "会话已删除")
                .set(T_CHAT_TASK.FINISHED_AT, clockNow)
                .set(T_CHAT_TASK.UPDATE_TIME, clockNow)
                .where(T_CHAT_TASK.USER_ID.eq(userId))
                .and(T_CHAT_TASK.CONVERSATION_ID.eq(conversationId))
                .and(T_CHAT_TASK.STATUS.eq("RUNNING"))
                .execute();
    }

    private ChatTaskDO toDO(TChatTaskRecord r) {
        ChatTaskDO d = new ChatTaskDO();
        d.setId(r.getId());
        d.setUserId(r.getUserId());
        d.setConversationId(r.getConversationId());
        d.setRequestId(r.getRequestId());
        d.setRequestFingerprint(r.getRequestFingerprint());
        d.setKbId(r.getKbId());
        d.setUserMessageId(r.getUserMessageId());
        d.setAssistantMessageId(r.getAssistantMessageId());
        d.setStatus(r.getStatus());
        d.setErrorCode(r.getErrorCode());
        d.setErrorMessage(r.getErrorMessage());
        d.setDeadlineAt(JooqPgSupport.toDate(r.getDeadlineAt()));
        d.setFinishedAt(JooqPgSupport.toDate(r.getFinishedAt()));
        d.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        d.setUpdateTime(JooqPgSupport.toDate(r.getUpdateTime()));
        return d;
    }
}
