package com.documind.repository.rerank;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Optional JEV (noul) contextual necessary-evidence scorer configuration. */
@Data
@Component
@ConfigurationProperties(prefix = "rag.jev")
public class JevProperties {
    private boolean enabled = false;
    private String protocol = "systemone";
    private String url;
    private String apiKey;
    private String model = "typesafe/jev-1.13";
    private String reasoningEffort = "none";
    private int timeoutSeconds = 60;
    private int batchSize = 20;
    /** Minimum confidence required before a host-prepared quick-answer candidate is used. */
    private double quickAnswerMinConfidence = .80;
    /** Official/systemone cross-user micro-batching; disabled by default until verified on target JEV. */
    private boolean crossUserBatchEnabled = false;
    private int crossUserBatchMinSize = 4;
    private int crossUserBatchMaxSize = 50;
    private int crossUserBatchMaxChars = 48_000;
    private long crossUserBatchMinWaitMs = 2;
    private long crossUserBatchMaxWaitMs = 5;
    private int crossUserBatchQueueCapacity = 1024;
    /** Explicit isolation domain; when blank, requires authenticated UserContext.getUserId(). */
    private String isolationDomain = "";

    public boolean isConfigured() {
        return enabled
                && url != null
                && !url.isBlank()
                && model != null
                && !model.isBlank();
    }
}
