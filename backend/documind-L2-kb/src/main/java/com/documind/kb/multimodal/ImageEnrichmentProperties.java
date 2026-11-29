package com.documind.kb.multimodal;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties("rag.document.multimodal")
public class ImageEnrichmentProperties {
    private boolean enabled = true;
    private String modelId = "";
    private int maxRetries = 3;
    private int timeoutSeconds = 600;
    private int maxOutputTokens = 8192;
    private int maxOutputChars = 100_000;
    private String ocrLanguage = "chi_sim+eng";
}
