package com.documind.kb.enums;

import lombok.Getter;

/**
 * 定时任务执行状态枚举
 */
@Getter
public enum ScheduleRunStatus {

    /**
     * 正在运行
     */
    RUNNING("running"),

    /**
     * 执行成功
     */
    SUCCESS("success"),

    /**
     * 执行失败
     */
    FAILED("failed"),

    /**
     * 已跳过（如文件未变更）
     */
    SKIPPED("skipped");

    private final String code;

    ScheduleRunStatus(String code) {
        this.code = code;
    }
}
