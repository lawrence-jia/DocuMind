package com.documind.rag.attachment;

import com.documind.repository.resource.*;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ResourceUrlResolver {
    private final ResourceAccessService access;
    private final ResourceCatalog resources;
    private final ResourceProperties properties;

    public record Resolved(String url, Date expiresAt) {}

    public Resolved external(String user, String reference) {
        access.require(user, reference);
        if (!properties.isProxyEnabled())
            return new Resolved(
                    resources.presigned(reference),
                    new Date(
                            System.currentTimeMillis()
                                    + Math.max(1, Math.min(600, properties.getGrantSeconds()))
                                            * 1000L));
        var grant = resources.grant(reference, user);
        String base = properties.getExternalBaseUrl().replaceAll("/+$", "");
        return new Resolved(base + "/api/documind/r/" + grant.token(), grant.expiresAt());
    }

    /** Only use the returned value at an outbound boundary; never write it back to stored text. */
    public String externalMarkdown(String user, String markdown) {
        var found = ResourceCatalog.REFERENCE.matcher(markdown);
        var result = new StringBuffer();
        var cache = new HashMap<String, String>();
        while (found.find()) {
            String url = cache.computeIfAbsent(found.group(), ref -> external(user, ref).url());
            found.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(url));
        }
        found.appendTail(result);
        return result.toString();
    }
}
