package com.documind.kb.dao.entity;

import com.baomidou.mybatisplus.annotation.*;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName(value = "t_knowledge_chunk", autoResultMap = true)
public class KnowledgeChunkDO {

    /** ID */
    @TableId(type = IdType.ASSIGN_ID)
    private String id;
    private String generationTaskId;

    /** 知识库ID */
    private String kbId;

    /** 文档ID */
    private String docId;

    /** 分块序号（从0开始） */
    private Integer chunkIndex;

    /** 分块正文内容 */
    private String content;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer startOffset;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer endOffset;

    @Builder.Default private Boolean published=true;
    private String contextHeader;

    /** Canonical body including synthetic table context; empty when identical to source content. */
    private String contextBody;

    public String contextualBody() {
        return contextBody == null || contextBody.isEmpty() ? content : contextBody;
    }

    @TableField(typeHandler = com.documind.foundation.database.JsonbTypeHandler.class)
    private String sourceLocators;

    private String chunkType;
    private String parentChunkId;
    private String imageRef;
    private Long parseVersion;
    private String preChunkId, nextChunkId;

    @TableField(typeHandler = com.documind.foundation.database.JsonbTypeHandler.class)
    private String relationChunks;

    @TableField(typeHandler = com.documind.foundation.database.JsonbTypeHandler.class)
    private String evidenceChunkIds;

    private String indexContent;

    public String embeddingContent() {
        return indexContent != null && !indexContent.isBlank()
                ? indexContent
                : com.documind.doc.chunk.blockaware.AdaptiveSplitter.indexBody(
                        contextualBody(), contextHeader);
    }

    public void buildIndexContent(String title) {
        String body =
                com.documind.doc.chunk.blockaware.AdaptiveSplitter.indexBody(
                        contextualBody(), contextHeader);
        String normalized =
                title == null
                        ? ""
                        : com.documind.doc.chunk.blockaware.AdaptiveSplitter.indexBody(title, "");
        indexContent = normalized.isEmpty() ? body : normalized + "\n" + body;
    }

    /** 内容哈希（用于幂等/去重） */
    private String contentHash;

    /** 字符数（可用于统计/调参） */
    private Integer charCount;

    /** Token数（可选） */
    private Integer tokenCount;

    /** 是否启用 0：禁用 1：启用 */
    private Integer enabled;

    /** 创建人 */
    private String createdBy;

    /** 修改人 */
    private String updatedBy;

    /** 创建时间 */
    @TableField(fill = FieldFill.INSERT)
    private Date createTime;

    /** 更新时间 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private Date updateTime;

    /** 是否删除 0：正常 1：删除 */
    @TableLogic private Integer deleted;
}
