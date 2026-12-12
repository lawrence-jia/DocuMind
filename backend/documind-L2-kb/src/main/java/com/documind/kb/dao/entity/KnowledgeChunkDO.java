package com.documind.kb.dao.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeChunkDO {

    private String id;
    private String generationTaskId;
    private String kbId;
    private String docId;
    private Integer chunkIndex;
    private String content;
    private Integer startOffset;
    private Integer endOffset;
    @Builder.Default private Boolean published = true;
    private String contextHeader;
    private String contextBody;

    public String contextualBody() {
        return contextBody == null || contextBody.isEmpty() ? content : contextBody;
    }

    private String sourceLocators;
    private String chunkType;
    private String parentChunkId;
    private String imageRef;
    private Long parseVersion;
    private String preChunkId, nextChunkId;
    private String relationChunks;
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

    private String contentHash;
    private Integer charCount;
    private Integer tokenCount;
    private Integer enabled;
    private String createdBy;
    private String updatedBy;
    private Date createTime;
    private Date updateTime;
    private Integer deleted;
}
