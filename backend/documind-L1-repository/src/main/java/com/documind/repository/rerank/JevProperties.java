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

    public boolean isConfigured() {
        return enabled
                && url != null
                && !url.isBlank()
                && model != null
                && !model.isBlank();
    }
}
