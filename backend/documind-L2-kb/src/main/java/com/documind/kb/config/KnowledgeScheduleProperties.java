package com.documind.kb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.validation.annotation.Validated;

@Data
@Validated
@Configuration
@ConfigurationProperties(prefix = "rag.kb.schedule")
public class KnowledgeScheduleProperties {
    /**
     * 定时扫描间隔（毫秒）
     */
    private Long scanDelayMs = 10000L;

    /**
     * 分布式锁持有时长（秒）
     */
    private Long lockSeconds = 900L;

    /**
     * 每次扫描批量大小
     */
    private Integer batchSize = 20;

    /**
     * 定时拉取最小间隔（秒）
     */
    private Long minIntervalSeconds = 60L;

    /**
     * 单次分块任务从提交起的最大时长（分钟），超时直接失败，不自动重试
     */
    private Long runningTimeoutMinutes = 30L;
    /** 专用刷新工作线程与有界等待队列。 */
    private Integer refreshWorkers = 4;
    private Integer refreshQueueCapacity = 20;
    private Integer shutdownWaitSeconds = 30;
    /** 文件回收只重试删除，不重跑分块。 */
    private Integer cleanupBatchSize = 50;
    private Integer cleanupRetrySeconds = 60;
    private Integer cleanupClaimSeconds = 120;
    /** 失败上传保留删除墓碑，定期再清一次，覆盖迟到的 PUT。 */
    private Integer cleanupRescanSeconds = 3600;

}
