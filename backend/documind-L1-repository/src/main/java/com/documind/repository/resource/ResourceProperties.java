package com.documind.repository.resource;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;

@Data
@Component
@ConfigurationProperties(prefix = "rag.resources")
public class ResourceProperties {
    private int orphanGraceMinutes = 60;
    private int temporaryHours = 24;
    private int grantSeconds = 300;
    private String externalBaseUrl = "";
    private boolean proxyEnabled = true;
    private List<String> keepImageHosts = new ArrayList<>();

    public boolean keepImageUrl(String value) {
        try {
            String host = java.net.URI.create(value).getHost();
            return host != null
                    && keepImageHosts.stream()
                            .anyMatch(allowed -> host.equalsIgnoreCase(allowed.trim()));
        } catch (Exception invalid) {
            return false;
        }
    }
}
