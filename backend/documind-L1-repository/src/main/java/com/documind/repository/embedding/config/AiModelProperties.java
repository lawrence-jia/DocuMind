package com.documind.repository.embedding.config;

import lombok.Data;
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

    /** 每批按条数和 Unicode 字符总量限流；失败不自动重试。 */
    private int embeddingMaxConcurrent = 4;
    private int embeddingBatchSize = 32;
    private int embeddingBatchMaxChars = 32_000;

    private ModelGroup embedding = new ModelGroup();
    private ModelGroup chat = new ModelGroup();
    private ModelGroup rerank = new ModelGroup();

    @Data
    public static class ModelGroup {
        private String defaultModel;
        private List<ModelCandidate> candidates = new ArrayList<>();
    }

    @Data
    public static class ModelCandidate {
        private String id;
        private String provider;
        private String model;
        private String url;
        private Integer dimension = 1536;
        private Integer priority = 1;
        private Boolean enabled = true;
        private Boolean supportsThinking = false;
    }
}
