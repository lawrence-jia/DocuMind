package com.documind.rag.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TMessageRecord;
import com.documind.rag.dao.entity.ChatMessageDO;
import com.documind.rag.dao.entity.ChatMessageRow;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_CHAT_TASK;
import static com.documind.jooq.Tables.T_MESSAGE;
import static com.documind.jooq.Tables.T_MESSAGE_FEEDBACK;

@Repository
@RequiredArgsConstructor
public class ChatMessageMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;

    private final DSLContext dsl;

    public ChatMessageDO selectById(String id) {
        if (id == null) {
            return null;
        }
        return dsl.selectFrom(T_MESSAGE)
                .where(T_MESSAGE.ID.eq(id))
                .and(T_MESSAGE.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public int insert(ChatMessageDO m) {
        if (m.getId() == null) {
            m.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (m.getCreateTime() == null) {
            m.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (m.getUpdateTime() == null) {
            m.setUpdateTime(JooqPgSupport.toDate(now));
        }
        if (m.getDeleted() == null) {
            m.setDeleted(0);
        }
        return dsl.insertInto(T_MESSAGE)
                .set(T_MESSAGE.ID, m.getId())
                .set(T_MESSAGE.CONVERSATION_ID, m.getConversationId())
                .set(T_MESSAGE.USER_ID, m.getUserId())
                .set(T_MESSAGE.ROLE, m.getRole())
                .set(T_MESSAGE.CONTENT, m.getContent())
                .set(T_MESSAGE.SOURCES, JooqPgSupport.jsonb(m.getSources()))
                .set(T_MESSAGE.IMAGES, JooqPgSupport.jsonb(m.getImages()))
                .set(T_MESSAGE.ATTACHMENTS, JooqPgSupport.jsonb(m.getAttachments()))
                .set(T_MESSAGE.CREATE_TIME, JooqPgSupport.toLocalDateTime(m.getCreateTime()))
                .set(T_MESSAGE.UPDATE_TIME, JooqPgSupport.toLocalDateTime(m.getUpdateTime()))
                .set(T_MESSAGE.DELETED, m.getDeleted().shortValue())
                .execute();
    }

    public int updateById(ChatMessageDO m) {
        LocalDateTime updateTime = m.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(m.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_MESSAGE)
                .set(T_MESSAGE.CONTENT, m.getContent())
                .set(T_MESSAGE.SOURCES, JooqPgSupport.jsonb(m.getSources()))
                .set(T_MESSAGE.IMAGES, JooqPgSupport.jsonb(m.getImages()))
                .set(T_MESSAGE.ATTACHMENTS, JooqPgSupport.jsonb(m.getAttachments()))
                .set(T_MESSAGE.UPDATE_TIME, updateTime)
                .where(T_MESSAGE.ID.eq(m.getId()))
                .and(T_MESSAGE.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int softDeleteByConversation(String userId, String conversationId) {
        return dsl.update(T_MESSAGE)
                .set(T_MESSAGE.DELETED, DELETED)
                .set(T_MESSAGE.UPDATE_TIME, LocalDateTime.now())
                .where(T_MESSAGE.USER_ID.eq(userId))
                .and(T_MESSAGE.CONVERSATION_ID.eq(conversationId))
                .and(T_MESSAGE.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public List<ChatMessageRow> history(String userId, String conversationId, int limit, int offset) {
        var m = T_MESSAGE.as("m");
        var t = T_CHAT_TASK.as("t");
        var f = T_MESSAGE_FEEDBACK.as("f");

        return dsl.select(
                        m.ID, m.CONVERSATION_ID, m.USER_ID, m.ROLE, m.CONTENT,
                        m.SOURCES, m.IMAGES, m.ATTACHMENTS, m.CREATE_TIME, m.UPDATE_TIME, m.DELETED,
                        t.ID.as("task_id"), t.STATUS, t.ERROR_CODE, t.ERROR_MESSAGE, f.VOTE)
                .from(m)
                .leftJoin(t).on(t.ASSISTANT_MESSAGE_ID.eq(m.ID)
                        .and(t.USER_ID.eq(m.USER_ID))
                        .and(t.CONVERSATION_ID.eq(m.CONVERSATION_ID)))
                .leftJoin(f).on(f.MESSAGE_ID.eq(m.ID)
                        .and(f.USER_ID.eq(m.USER_ID))
                        .and(f.DELETED.eq(NOT_DELETED)))
                .where(m.USER_ID.eq(userId))
                .and(m.CONVERSATION_ID.eq(conversationId))
                .and(m.DELETED.eq(NOT_DELETED))
                .orderBy(m.CREATE_TIME.desc(), m.ID.desc())
                .limit(limit)
                .offset(offset)
                .fetch(r -> {
                    ChatMessageRow row = new ChatMessageRow();
                    row.setId(r.get(m.ID));
                    row.setConversationId(r.get(m.CONVERSATION_ID));
                    row.setUserId(r.get(m.USER_ID));
                    row.setRole(r.get(m.ROLE));
                    row.setContent(r.get(m.CONTENT));
                    row.setSources(JooqPgSupport.jsonbString(r.get(m.SOURCES)));
                    row.setImages(JooqPgSupport.jsonbString(r.get(m.IMAGES)));
                    row.setAttachments(JooqPgSupport.jsonbString(r.get(m.ATTACHMENTS)));
                    row.setCreateTime(JooqPgSupport.toDate(r.get(m.CREATE_TIME)));
                    row.setUpdateTime(JooqPgSupport.toDate(r.get(m.UPDATE_TIME)));
                    row.setDeleted(r.get(m.DELETED) == null ? null : r.get(m.DELETED).intValue());
                    row.setTaskId(r.get("task_id", String.class));
                    row.setStatus(r.get(t.STATUS));
                    row.setErrorCode(r.get(t.ERROR_CODE));
                    row.setErrorMessage(r.get(t.ERROR_MESSAGE));
                    Short vote = r.get(f.VOTE);
                    row.setVote(vote == null ? null : vote.intValue());
                    return row;
                });
    }

    private ChatMessageDO toDO(TMessageRecord r) {
        ChatMessageDO d = new ChatMessageDO();
        d.setId(r.getId());
        d.setConversationId(r.getConversationId());
        d.setUserId(r.getUserId());
        d.setRole(r.getRole());
        d.setContent(r.getContent());
        d.setSources(JooqPgSupport.jsonbString(r.getSources()));
        d.setImages(JooqPgSupport.jsonbString(r.getImages()));
        d.setAttachments(JooqPgSupport.jsonbString(r.getAttachments()));
        d.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        d.setUpdateTime(JooqPgSupport.toDate(r.getUpdateTime()));
        d.setDeleted(r.getDeleted() == null ? null : r.getDeleted().intValue());
        return d;
    }
}
