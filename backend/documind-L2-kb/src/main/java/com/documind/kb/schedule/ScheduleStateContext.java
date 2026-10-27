package com.documind.kb.schedule;

import lombok.Builder;
import lombok.Data;

import java.util.Date;

/**
 * 调度执行状态上下文
 */
@Data
@Builder
public class ScheduleStateContext {
    private String execId;
    private String docId;
    private String kbId;
    private String cronExpr;
    private Date startTime;
    private Date nextRunTime;
}
