package com.documind.kb.service.impl;

import com.documind.doc.parser.*;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.foundation.file.FileFormats;
import com.documind.foundation.http.PublicFileHttpClient;

import org.springframework.stereotype.Component;

import java.io.*;
import java.util.*;

/**
 * Resolve engine bytes, inline payloads, then remote images; persist only through document
 * bindings.
 */
@Component
public class DocumentAssetResolver {
    private final PublicFileHttpClient http;
    private final com.documind.repository.resource.ResourceProperties properties;

    public DocumentAssetResolver(
            PublicFileHttpClient http,
            com.documind.repository.resource.ResourceProperties properties) {
        this.http = http;
        this.properties = properties;
    }

    public DocumentExtraction resolve(DocumentExtraction source) {
        var assets = new ArrayList<DocumentExtraction.Asset>();
        for (var asset : source.assets())
            assets.add(
                    properties.keepImageUrl(asset.originalRef())
                            ? new DocumentExtraction.Asset(
                                    asset.id(),
                                    asset.originalRef(),
                                    asset.mimeType(),
                                    asset.ocrText(),
                                    "external_kept",
                                    asset.data())
                            : asset);
        var refs = new HashSet<String>();
        for (var asset : assets) refs.add(asset.originalRef());
        var warnings = new ArrayList<String>();
        long total = assets.stream().mapToLong(a -> a.data().length).sum();
        for (var image : ImageReferences.scan(source.markdown())) {
            String value = image.value();
            if (!refs.add(value)) continue;
            byte[] data;
            try {
                if (value.startsWith("data:")) {
                    int comma = value.indexOf(',');
                    if (comma < 0
                            || !value.substring(0, comma)
                                    .matches("data:image/[A-Za-z0-9.+-]+;base64"))
                        throw new IOException("无效的图片 data URI");
                    if (value.length() > 24 * 1024 * 1024) throw new IOException("内嵌图片超过上限");
                    data = Base64.getDecoder().decode(value.substring(comma + 1));
                } else if (value.startsWith("http://") || value.startsWith("https://")) {
                    String url = org.jsoup.parser.Parser.unescapeEntities(value, false);
                    try (var response = http.openStream(url, Map.of(), 16 * 1024 * 1024L)) {
                        data = response.bodyStream().readAllBytes();
                    }
                } else {
                    warnings.add("图片缺少文件资产: " + safe(value));
                    continue;
                }
                var format =
                        FileFormats.detect(
                                new BufferedInputStream(new ByteArrayInputStream(data)), value);
                if (!format.mimeType().startsWith("image/")) throw new IOException("图片引用返回了非图片内容");
                total += data.length;
                if (total > 64 * 1024 * 1024L || assets.size() >= 500)
                    throw new ServiceException("文档图片资产超过提取上限");
                assets.add(
                        new DocumentExtraction.Asset(
                                ExtractionResults.sha256(data),
                                value,
                                format.mimeType(),
                                "",
                                properties.keepImageUrl(value)
                                        ? "external_kept"
                                        : "inline_or_remote",
                                data));
            } catch (ServiceException e) {
                if (value.startsWith("data:") || e.getMessage().contains("提取上限")) throw e;
                warnings.add("远程图片获取失败，保留原引用: " + safe(value));
            } catch (Exception e) {
                if (value.startsWith("data:")) throw new ServiceException("内嵌图片无效，未发布不完整的解析结果");
                warnings.add("远程图片获取失败，保留原引用: " + safe(value));
            }
        }
        var order = new HashMap<String, Integer>();
        int number = 0;
        for (var ref : ImageReferences.scan(source.markdown()))
            order.putIfAbsent(ref.value(), number++);
        assets.sort(
                Comparator.comparingInt(
                        a -> order.getOrDefault(a.originalRef(), Integer.MAX_VALUE)));
        var metadata = new LinkedHashMap<>(source.metadata());
        if (!warnings.isEmpty()) metadata.put("warnings", warnings.stream().limit(50).toList());
        return new DocumentExtraction(
                source.markdown(), source.engine(), metadata, source.sourceBlocks(), assets);
    }

    private static String safe(String reference) {
        if (reference.startsWith("http")) {
            String origin = com.documind.foundation.http.SafeEndpoint.origin(reference);
            return origin == null ? "外部地址" : origin;
        }
        return reference.substring(0, Math.min(reference.length(), 100));
    }
}
