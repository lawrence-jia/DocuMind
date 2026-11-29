package com.documind.kb.multimodal;

import com.fasterxml.jackson.annotation.JsonIgnore;

import lombok.Data;

import java.util.Date;

@Data
public class ImageTask {
    private String id,
            docId,
            kbId,
            taskId,
            parentChunkId,
            imageRef,
            sourceType,
            sourceLocators,
            status,
            errorMessage,
            resultJson;
    @JsonIgnore private String cachedOcr, leaseToken;
    private Boolean ocrEnabled;
    private String ocrLanguage, modelId;
    private Long parseVersion;
    private Integer attempts;
    private Date dispatchedAt, availableAt, leaseUntil, createTime, updateTime;
}
