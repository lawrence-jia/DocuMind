package com.documind.rag.controller.dto;

import jakarta.validation.constraints.*;
import lombok.Data;

@Data
public class ConversationPageQuery {
    @Min(1) @Max(10_000)
    private int page = 1;
    @Min(1) @Max(200)
    private int size = 50;
}
