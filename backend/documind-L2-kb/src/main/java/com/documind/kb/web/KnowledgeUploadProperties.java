package com.documind.kb.web;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;
@Data
@Component
@Validated
@ConfigurationProperties(prefix="rag.kb.upload")
public class KnowledgeUploadProperties {
    @Min(1) private int maxConcurrent = 4;
    @Min(30) private int leaseSeconds = 120;
}
