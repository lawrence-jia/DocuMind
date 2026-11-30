package com.documind.rag.attachment;

import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface ChatAttachmentMapper {
    void insert(@Param("a") ChatAttachmentDO attachment);

    ChatAttachmentDO find(@Param("id") String id);

    ChatAttachmentDO lock(@Param("id") String id);

    void parsed(@Param("a") ChatAttachmentDO attachment);

    int bindMessage(@Param("a") ChatAttachmentDO attachment);

    List<ChatAttachmentDO> forMessage(
            @Param("user") String userId, @Param("message") String messageId);

    List<ChatAttachmentDO> forContext(
            @Param("user") String user,
            @Param("conversation") String conversation,
            @Param("message") String message);

    List<ChatAttachmentDO> expired();

    void expire(@Param("id") String id);

    int deleteUnbound(@Param("user") String userId, @Param("id") String id);

    List<ChatAttachmentDO> forConversation(
            @Param("user") String userId, @Param("conversation") String conversationId);

    void deleteConversation(
            @Param("user") String userId, @Param("conversation") String conversationId);
}
