package com.documind.kb.mq.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;

/**
 * 文档分块任务 MQ 事件
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeDocumentChunkEvent implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 文档 ID
     */
    private String docId;
    private String taskId;
    private Long taskVersion;
    private String reprocessStage;

    /**
     * 知识库 ID
     */
    private String kbId;

    /**
     * 操作人
     */
    private String operator;
}
