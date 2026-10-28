package com.documind.doc.parser;

import jakarta.validation.constraints.Min;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Data
@Component
@Validated
@ConfigurationProperties(prefix = "rag.document.parsing")
public class DocumentParsingProperties {
    @Min(1) private int maxChars = 2_000_000;
    @Min(1) private int timeoutSeconds = 60;
    @Min(1) private int workers = 2;
    @Min(1) private int queueCapacity = 4;
}
