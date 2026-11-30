package com.documind.rag.controller.dto;

import jakarta.validation.constraints.NotBlank;
import org.hibernate.validator.constraints.CodePointLength;

public record ConversationRenameRequest(@NotBlank @CodePointLength(max = 128) String title) { }
