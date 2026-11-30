package com.documind.kb.enums;

import lombok.Getter;

/**
 * 文档处理状态枚举
 */
@Getter
public enum DocumentStatus {

    /**
     * 文档待处理
     */
    PENDING("pending"),
    FINALIZING("finalizing"),
    COMPLETED("completed"),
    CANCELLED("cancelled"),

    /**
     * 文档处理中
     */
    RUNNING("running"),

    /**
     * 文档处理失败
     */
    FAILED("failed"),

    /**
     * 文档处理成功
     */
    SUCCESS("success");

    private final String code;

    DocumentStatus(String code) {
        this.code = code;
    }
}
