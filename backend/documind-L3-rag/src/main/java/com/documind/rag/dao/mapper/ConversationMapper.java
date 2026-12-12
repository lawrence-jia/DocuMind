package com.documind.rag.dao.mapper;

import com.documind.foundation.database.IdGenerator;
import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TConversationRecord;
import com.documind.rag.dao.entity.ConversationDO;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import static com.documind.jooq.Tables.T_CONVERSATION;
import static com.documind.jooq.Tables.T_CONVERSATION_SUMMARY;
import static com.documind.jooq.Tables.T_MESSAGE_FEEDBACK;

@Repository
@RequiredArgsConstructor
public class ConversationMapper {

    private static final short NOT_DELETED = (short) 0;
    private static final short DELETED = (short) 1;

    private final DSLContext dsl;

    public int insert(ConversationDO c) {
        if (c.getId() == null) {
            c.setId(IdGenerator.nextIdStr());
        }
        LocalDateTime now = LocalDateTime.now();
        if (c.getCreateTime() == null) {
            c.setCreateTime(JooqPgSupport.toDate(now));
        }
        if (c.getUpdateTime() == null) {
            c.setUpdateTime(JooqPgSupport.toDate(now));
        }
        if (c.getDeleted() == null) {
            c.setDeleted(0);
        }
        return dsl.insertInto(T_CONVERSATION)
                .set(T_CONVERSATION.ID, c.getId())
                .set(T_CONVERSATION.CONVERSATION_ID, c.getConversationId())
                .set(T_CONVERSATION.USER_ID, c.getUserId())
                .set(T_CONVERSATION.TITLE, c.getTitle())
                .set(T_CONVERSATION.LAST_TIME, JooqPgSupport.toLocalDateTime(c.getLastTime()))
                .set(T_CONVERSATION.CREATE_TIME, JooqPgSupport.toLocalDateTime(c.getCreateTime()))
                .set(T_CONVERSATION.UPDATE_TIME, JooqPgSupport.toLocalDateTime(c.getUpdateTime()))
                .set(T_CONVERSATION.DELETED, c.getDeleted().shortValue())
                .execute();
    }

    public ConversationDO findOwned(String userId, String conversationId) {
        return dsl.selectFrom(T_CONVERSATION)
                .where(T_CONVERSATION.USER_ID.eq(userId))
                .and(T_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                .and(T_CONVERSATION.DELETED.eq(NOT_DELETED))
                .fetchOne(this::toDO);
    }

    public ConversationDO lockOwned(String userId, String conversationId) {
        return dsl.selectFrom(T_CONVERSATION)
                .where(T_CONVERSATION.USER_ID.eq(userId))
                .and(T_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public int updateById(ConversationDO c) {
        LocalDateTime updateTime = c.getUpdateTime() != null
                ? JooqPgSupport.toLocalDateTime(c.getUpdateTime())
                : LocalDateTime.now();
        return dsl.update(T_CONVERSATION)
                .set(T_CONVERSATION.TITLE, c.getTitle())
                .set(T_CONVERSATION.LAST_TIME, JooqPgSupport.toLocalDateTime(c.getLastTime()))
                .set(T_CONVERSATION.UPDATE_TIME, updateTime)
                .where(T_CONVERSATION.ID.eq(c.getId()))
                .and(T_CONVERSATION.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int touchLastTime(String userId, String conversationId, Date now) {
        LocalDateTime ldt = JooqPgSupport.toLocalDateTime(now);
        return dsl.update(T_CONVERSATION)
                .set(T_CONVERSATION.LAST_TIME, ldt)
                .set(T_CONVERSATION.UPDATE_TIME, ldt)
                .where(T_CONVERSATION.USER_ID.eq(userId))
                .and(T_CONVERSATION.CONVERSATION_ID.eq(conversationId))
                .and(T_CONVERSATION.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int softDeleteById(String id) {
        return dsl.update(T_CONVERSATION)
                .set(T_CONVERSATION.DELETED, DELETED)
                .set(T_CONVERSATION.UPDATE_TIME, LocalDateTime.now())
                .where(T_CONVERSATION.ID.eq(id))
                .and(T_CONVERSATION.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int deleteFeedback(String userId, String conversationId) {
        return dsl.update(T_MESSAGE_FEEDBACK)
                .set(T_MESSAGE_FEEDBACK.DELETED, DELETED)
                .set(T_MESSAGE_FEEDBACK.UPDATE_TIME, LocalDateTime.now())
                .where(T_MESSAGE_FEEDBACK.USER_ID.eq(userId))
                .and(T_MESSAGE_FEEDBACK.CONVERSATION_ID.eq(conversationId))
                .and(T_MESSAGE_FEEDBACK.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public int deleteSummary(String userId, String conversationId) {
        return dsl.update(T_CONVERSATION_SUMMARY)
                .set(T_CONVERSATION_SUMMARY.DELETED, DELETED)
                .set(T_CONVERSATION_SUMMARY.UPDATE_TIME, LocalDateTime.now())
                .where(T_CONVERSATION_SUMMARY.USER_ID.eq(userId))
                .and(T_CONVERSATION_SUMMARY.CONVERSATION_ID.eq(conversationId))
                .and(T_CONVERSATION_SUMMARY.DELETED.eq(NOT_DELETED))
                .execute();
    }

    public List<ConversationDO> listOwned(String userId, int limit, int offset) {
        return dsl.selectFrom(T_CONVERSATION)
                .where(T_CONVERSATION.USER_ID.eq(userId))
                .and(T_CONVERSATION.DELETED.eq(NOT_DELETED))
                .orderBy(T_CONVERSATION.LAST_TIME.desc().nullsLast(), T_CONVERSATION.CONVERSATION_ID.desc())
                .limit(limit)
                .offset(offset)
                .fetch(this::toDO);
    }

    private ConversationDO toDO(TConversationRecord r) {
        ConversationDO d = new ConversationDO();
        d.setId(r.getId());
        d.setConversationId(r.getConversationId());
        d.setUserId(r.getUserId());
        d.setTitle(r.getTitle());
        d.setLastTime(JooqPgSupport.toDate(r.getLastTime()));
        d.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        d.setUpdateTime(JooqPgSupport.toDate(r.getUpdateTime()));
        d.setDeleted(r.getDeleted() == null ? null : r.getDeleted().intValue());
        return d;
    }
}
