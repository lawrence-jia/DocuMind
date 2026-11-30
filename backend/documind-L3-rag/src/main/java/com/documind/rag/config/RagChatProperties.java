package com.documind.rag.config;

import jakarta.validation.constraints.*;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Data
@Component
@Validated
@ConfigurationProperties(prefix = "rag.chat")
public class RagChatProperties {
    @Min(1) @Max(200) private int topK = 5;
    /** 余弦距离越小越相似；这是筛选阈值，不是相似度分数。 */
    @DecimalMin("0.0") @DecimalMax("2.0") private double maxDistance = 0.75;
    /** 证据正文按 Unicode 码点计预算，不能当成精确 Token 数。 */
    @Min(1) @Max(100_000) private int maxContextChars = 6000;
    @Min(1) @Max(32_768) private int maxOutputTokens = 1024;
    @Min(8192) @Max(1_000_000) private int maxInputBytes = 65536;
    @Min(0) @Max(100) private int historyKeepTurns = 8;
    @Min(0) @Max(100_000) private int maxHistoryChars = 4000;
    @Min(0) @Max(20_000) private int maxSummaryChars = 1600;
    @Min(2) @Max(200) private int summaryStartTurns = 9;
    @Min(1) @Max(5) private int maxSearchQuestions = 3;
    private boolean queryRewriteEnabled = true;
    private boolean summaryEnabled = true;
    private boolean dppDiversityEnabled = true;
    private boolean multihopExpansionEnabled = true;
    @Min(0) @Max(2) private int multihopMaxHops = 1;
    /** 首轮真实精排（JEV/Rerank）Top-1 分数不低于该阈值且无多子问题时跳过多跳扩展；0 表示关闭门控。 */
    @DecimalMin("0.0") @DecimalMax("1.0") private double multihopSkipThreshold = 0.85;
    @Min(1) @Max(20) private int multihopSeedCount = 5;
    @Min(1) @Max(20) private int multihopTermLimit = 15;
    @Min(1) @Max(200) private int multihopCandidateLimit = 30;
    @Min(1) @Max(3600) private int taskTimeoutSeconds = 300;
    @Min(1000) @Max(3_600_000) private long recoveryIntervalMs = 60_000;
    @Min(1) @Max(32) private int maxConcurrentTasks = 4;
    @Min(0) @Max(1000) private int maxQueuedTasks = 16;
    @Min(1) @Max(1_000_000) private int maxAnswerChars = 100_000;
}
