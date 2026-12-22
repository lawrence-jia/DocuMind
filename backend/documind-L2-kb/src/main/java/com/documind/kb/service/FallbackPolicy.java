package com.documind.kb.service;

import com.documind.foundation.exceptions.ClientException;

/** Applies only after the retrieval path has confirmed an absence of evidence. */
public enum FallbackPolicy {
    STRICT_ABSTAIN, GENERAL_FALLBACK;

    public static FallbackPolicy parse(String value) {
        if (value == null) return STRICT_ABSTAIN;
        try {
            return valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new ClientException("无效的知识库无依据回答策略");
        }
    }
}
