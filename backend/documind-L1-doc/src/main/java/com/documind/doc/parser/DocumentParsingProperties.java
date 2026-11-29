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
    @Min(1)
    private int maxChars = 2_000_000;

    @Min(1)
    private int timeoutSeconds = 60;

    @Min(1)
    private int workers = 2;

    @Min(1)
    private int queueCapacity = 4;

    /** Internal Python DocReader gRPC target, e.g. docreader:50051. */
    private String address = "";

    private boolean tls = false;
    private String apiKey = "";
    private String builtinRevision = "3";

    @Min(1)
    private int serviceTimeoutSeconds = 300;

    @Min(1)
    private long maxFileBytes = 50L * 1024 * 1024;

    @Min(1)
    private int maxResponseBytes = 64 * 1024 * 1024;

    /** Default-scope routing; the application currently has one trusted configuration scope. */
    private java.util.Map<String, String> rules = new java.util.LinkedHashMap<>();

    private Enhanced enhanced = new Enhanced();

    @Data
    public static class Enhanced {
        private String provider = "mineru";
        private String endpoint = "";
        private String apiKey = "";
        private String revision = "1";
        private String protocol = "legacy";
        private String model = "PaddleOCR-VL-1.6";
    }
}
