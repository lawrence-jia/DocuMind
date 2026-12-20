package com.documind.repository.embedding.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * AI 模型配置属性（集中绑定 application.yml 中的 ai 前缀）
 */
@Data
@Component
@ConfigurationProperties(prefix = "ai")
public class AiModelProperties {

    /** 文档入库可单独开启 429 退避，在线查询不重试。 */
    private int embeddingIngestRateRetries = 0;
    private int embeddingIngestRpm = 0;
    private int embeddingIngestTpm = 0;
    private int embeddingMaxConcurrent = 8;
    private int embeddingBatchSize = 32;
    private int embeddingBatchMaxChars = 32_000;
    /** 在线查询动态合批参数：空闲直发，繁忙时短窗口合批（2~5ms），高积压直接满批。 */
    private boolean embeddingDynamicBatchEnabled = true;
    private int embeddingDynamicBatchMinSize = 4;
    private int embeddingDynamicBatchMaxSize = 16;
    private long embeddingDynamicBatchMinWaitMs = 2;
    private long embeddingDynamicBatchMaxWaitMs = 5;
    private int embeddingDynamicBatchQueueCapacity = 1024;
    /** 合批安全域模式：USER（按登录用户隔离，未登录直通不跨用户合批）或 SHARED（显式单租户共享）。 */
    private String embeddingBatchIsolationMode = "USER";

    private ModelGroup embedding = new ModelGroup();
    private ChatModelGroup chat = new ChatModelGroup();
    private ModelGroup rerank = new ModelGroup();

    @Data
    public static class ChatModelGroup {
        private String defaultModel;
        private String visionModel;
        private List<ChatModelCandidate> candidates = new ArrayList<>();
    }

    @Data
    public static class ChatModelCandidate {
        private String id;
        private String protocol;
        private String model;
        private String url;
        @JsonIgnore
        @ToString.Exclude
        private transient String apiKey;
        private Boolean enabled = true;
        private boolean supportsImages=false;
        private int connectTimeoutSeconds = 10;
        private int readTimeoutSeconds = 60;
        private int callTimeoutSeconds = 240;
        private String maxTokensField = "max_tokens";
        private int maxEventBytes = 262_144;
        private long maxResponseBytes = 8_388_608;
    }

    @Data
    public static class ModelGroup {
        private String defaultModel;
        private List<ModelCandidate> candidates = new ArrayList<>();
    }

    @Data
    public static class ModelCandidate {
        @JsonIgnore @ToString.Exclude private transient String apiKey;
        private String id;
        private String provider;
        private String model;
        private String url;
        private Integer dimension = 1024;
        private boolean sendDimensions = true;
        private Integer priority = 1;
        private Boolean enabled = true;
        private boolean returnDocuments;
        private Boolean supportsThinking = false;
    }
}
