package com.documind.rag.attachment;

import com.documind.foundation.database.JooqPgSupport;
import com.documind.jooq.tables.records.TChatAttachmentRecord;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

import static com.documind.jooq.Tables.T_CHAT_ATTACHMENT;
import static com.documind.jooq.Tables.T_CONVERSATION;
import static com.documind.jooq.Tables.T_MESSAGE;

@Repository
@RequiredArgsConstructor
public class ChatAttachmentMapper {

    private static final short NOT_DELETED = (short) 0;

    private final DSLContext dsl;

    public void insert(ChatAttachmentDO a) {
        dsl.insertInto(T_CHAT_ATTACHMENT)
                .set(T_CHAT_ATTACHMENT.ID, a.getId())
                .set(T_CHAT_ATTACHMENT.USER_ID, a.getUserId())
                .set(T_CHAT_ATTACHMENT.NAME, a.getName())
                .set(T_CHAT_ATTACHMENT.FILE_TYPE, a.getFileType())
                .set(T_CHAT_ATTACHMENT.MIME_TYPE, a.getMimeType())
                .set(T_CHAT_ATTACHMENT.SIZE, a.getSize())
                .set(T_CHAT_ATTACHMENT.FILE_HASH, a.getFileHash())
                .set(T_CHAT_ATTACHMENT.RESOURCE_REF, a.getResourceRef())
                .set(T_CHAT_ATTACHMENT.KIND, a.getKind())
                .set(T_CHAT_ATTACHMENT.STATUS, a.getStatus())
                .set(T_CHAT_ATTACHMENT.EXPIRES_AT, JooqPgSupport.toLocalDateTime(a.getExpiresAt()))
                .execute();
    }

    public ChatAttachmentDO find(String id) {
        return dsl.selectFrom(T_CHAT_ATTACHMENT)
                .where(T_CHAT_ATTACHMENT.ID.eq(id))
                .fetchOne(this::toDO);
    }

    public ChatAttachmentDO lock(String id) {
        return dsl.selectFrom(T_CHAT_ATTACHMENT)
                .where(T_CHAT_ATTACHMENT.ID.eq(id))
                .forUpdate()
                .fetchOne(this::toDO);
    }

    public void parsed(ChatAttachmentDO a) {
        LocalDateTime now = LocalDateTime.now();
        dsl.update(T_CHAT_ATTACHMENT)
                .set(T_CHAT_ATTACHMENT.STATUS, a.getStatus())
                .set(T_CHAT_ATTACHMENT.EXTRACTION_JSON, JooqPgSupport.jsonb(a.getExtractionJson()))
                .set(T_CHAT_ATTACHMENT.ERROR_MESSAGE, a.getErrorMessage())
                .set(T_CHAT_ATTACHMENT.UPDATE_TIME, now)
                .where(T_CHAT_ATTACHMENT.ID.eq(a.getId()))
                .and(T_CHAT_ATTACHMENT.STATUS.eq("parsing"))
                .and(T_CHAT_ATTACHMENT.EXPIRES_AT.gt(now))
                .execute();
    }

    public int bindMessage(ChatAttachmentDO a) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.update(T_CHAT_ATTACHMENT)
                .set(T_CHAT_ATTACHMENT.MESSAGE_ID, a.getMessageId())
                .set(T_CHAT_ATTACHMENT.CONVERSATION_ID, a.getConversationId())
                .set(T_CHAT_ATTACHMENT.EXPIRES_AT, JooqPgSupport.toLocalDateTime(a.getExpiresAt()))
                .set(T_CHAT_ATTACHMENT.UPDATE_TIME, now)
                .where(T_CHAT_ATTACHMENT.ID.eq(a.getId()))
                .and(T_CHAT_ATTACHMENT.USER_ID.eq(a.getUserId()))
                .and(T_CHAT_ATTACHMENT.MESSAGE_ID.isNull())
                .and(T_CHAT_ATTACHMENT.STATUS.eq("ready"))
                .and(T_CHAT_ATTACHMENT.EXPIRES_AT.gt(now))
                .execute();
    }

    public List<ChatAttachmentDO> forMessage(String userId, String messageId) {
        return dsl.selectFrom(T_CHAT_ATTACHMENT)
                .where(T_CHAT_ATTACHMENT.USER_ID.eq(userId))
                .and(T_CHAT_ATTACHMENT.MESSAGE_ID.eq(messageId))
                .orderBy(T_CHAT_ATTACHMENT.CREATE_TIME, T_CHAT_ATTACHMENT.ID)
                .fetch(this::toDO);
    }

    public List<ChatAttachmentDO> forContext(String user, String conversation, String message) {
        var a = T_CHAT_ATTACHMENT.as("a");
        var m = T_MESSAGE.as("m");
        var cur = T_MESSAGE.as("cur");
        var c = T_CONVERSATION.as("c");
        LocalDateTime now = LocalDateTime.now();

        return dsl.select(a.fields())
                .from(a)
                .join(m).on(m.ID.eq(a.MESSAGE_ID)
                        .and(m.USER_ID.eq(a.USER_ID))
                        .and(m.DELETED.eq(NOT_DELETED)))
                .join(cur).on(cur.ID.eq(message)
                        .and(cur.USER_ID.eq(user))
                        .and(cur.CONVERSATION_ID.eq(conversation))
                        .and(cur.DELETED.eq(NOT_DELETED)))
                .join(c).on(c.CONVERSATION_ID.eq(a.CONVERSATION_ID)
                        .and(c.USER_ID.eq(a.USER_ID))
                        .and(c.DELETED.eq(NOT_DELETED)))
                .where(a.USER_ID.eq(user))
                .and(a.CONVERSATION_ID.eq(conversation))
                .and(a.STATUS.eq("ready"))
                .and(a.EXPIRES_AT.isNull().or(a.EXPIRES_AT.gt(now)))
                .and(m.CREATE_TIME.lt(cur.CREATE_TIME)
                        .or(m.CREATE_TIME.eq(cur.CREATE_TIME).and(m.ID.le(cur.ID))))
                .orderBy(m.CREATE_TIME.desc(), m.ID.desc(), a.ID)
                .limit(20)
                .fetch(r -> toDO(r.into(T_CHAT_ATTACHMENT)));
    }

    public List<ChatAttachmentDO> expired() {
        return dsl.selectFrom(T_CHAT_ATTACHMENT)
                .where(T_CHAT_ATTACHMENT.EXPIRES_AT.lt(LocalDateTime.now()))
                .and(T_CHAT_ATTACHMENT.STATUS.notIn("expired", "deleted"))
                .orderBy(T_CHAT_ATTACHMENT.EXPIRES_AT)
                .limit(100)
                .fetch(this::toDO);
    }

    public void expire(String id) {
        LocalDateTime now = LocalDateTime.now();
        dsl.update(T_CHAT_ATTACHMENT)
                .set(T_CHAT_ATTACHMENT.STATUS, "expired")
                .set(T_CHAT_ATTACHMENT.EXTRACTION_JSON, (org.jooq.JSONB) null)
                .set(T_CHAT_ATTACHMENT.UPDATE_TIME, now)
                .where(T_CHAT_ATTACHMENT.ID.eq(id))
                .and(T_CHAT_ATTACHMENT.EXPIRES_AT.lt(now))
                .execute();
    }

    public int deleteUnbound(String userId, String id) {
        LocalDateTime now = LocalDateTime.now();
        return dsl.update(T_CHAT_ATTACHMENT)
                .set(T_CHAT_ATTACHMENT.STATUS, "deleted")
                .set(T_CHAT_ATTACHMENT.EXTRACTION_JSON, (org.jooq.JSONB) null)
                .set(T_CHAT_ATTACHMENT.EXPIRES_AT, now)
                .set(T_CHAT_ATTACHMENT.UPDATE_TIME, now)
                .where(T_CHAT_ATTACHMENT.USER_ID.eq(userId))
                .and(T_CHAT_ATTACHMENT.ID.eq(id))
                .and(T_CHAT_ATTACHMENT.MESSAGE_ID.isNull())
                .execute();
    }

    public List<ChatAttachmentDO> forConversation(String userId, String conversationId) {
        return dsl.selectFrom(T_CHAT_ATTACHMENT)
                .where(T_CHAT_ATTACHMENT.USER_ID.eq(userId))
                .and(T_CHAT_ATTACHMENT.CONVERSATION_ID.eq(conversationId))
                .fetch(this::toDO);
    }

    public void deleteConversation(String userId, String conversationId) {
        LocalDateTime now = LocalDateTime.now();
        dsl.update(T_CHAT_ATTACHMENT)
                .set(T_CHAT_ATTACHMENT.STATUS, "deleted")
                .set(T_CHAT_ATTACHMENT.EXTRACTION_JSON, (org.jooq.JSONB) null)
                .set(T_CHAT_ATTACHMENT.EXPIRES_AT, now)
                .where(T_CHAT_ATTACHMENT.USER_ID.eq(userId))
                .and(T_CHAT_ATTACHMENT.CONVERSATION_ID.eq(conversationId))
                .execute();
    }

    private ChatAttachmentDO toDO(TChatAttachmentRecord r) {
        ChatAttachmentDO d = new ChatAttachmentDO();
        d.setId(r.getId());
        d.setUserId(r.getUserId());
        d.setConversationId(r.getConversationId());
        d.setMessageId(r.getMessageId());
        d.setName(r.getName());
        d.setFileType(r.getFileType());
        d.setMimeType(r.getMimeType());
        d.setSize(r.getSize());
        d.setFileHash(r.getFileHash());
        d.setResourceRef(r.getResourceRef());
        d.setKind(r.getKind());
        d.setStatus(r.getStatus());
        d.setExtractionJson(JooqPgSupport.jsonbString(r.getExtractionJson()));
        d.setErrorMessage(r.getErrorMessage());
        d.setExpiresAt(JooqPgSupport.toDate(r.getExpiresAt()));
        d.setCreateTime(JooqPgSupport.toDate(r.getCreateTime()));
        d.setUpdateTime(JooqPgSupport.toDate(r.getUpdateTime()));
        return d;
    }
}
