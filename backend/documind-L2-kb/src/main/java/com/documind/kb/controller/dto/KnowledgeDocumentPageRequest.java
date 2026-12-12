package com.documind.kb.controller.dto;

import lombok.Data;

@Data
public class KnowledgeDocumentPageRequest {
    private long current = 1;
    private long size = 10;
    private String status;
    private String keyword;
}
