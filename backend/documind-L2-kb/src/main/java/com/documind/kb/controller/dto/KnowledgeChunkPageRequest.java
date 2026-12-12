package com.documind.kb.controller.dto;

import lombok.Data;

@Data
public class KnowledgeChunkPageRequest {
    private long current = 1;
    private long size = 10;
    private Integer enabled;
}
