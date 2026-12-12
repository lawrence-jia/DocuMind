package com.documind.doc.chunk.blockaware;

import com.documind.doc.parser.DocumentExtraction;
import com.documind.doc.parser.ExtractionNormalizer;
import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 知识库直切的统一入口：上传、编辑、执行共用同一套参数解析与校验。 长度按 Unicode 码点计数（中文、英文、emoji 均按字符处理），不是 Token 数。 */
@Service
@RequiredArgsConstructor
public class DocumentChunkingService {
    private final ObjectMapper objectMapper;

    public record Configuration(ChunkingMode mode, AdaptiveOptions options, String json) {}

    public Configuration resolve(String strategy, String rawConfig) {
        ChunkingMode mode;
        try {
            // 兼容旧文档未填写策略的情况；显式填写的未知策略必须报错。
            mode =
                    strategy == null || strategy.isBlank()
                            ? ChunkingMode.AUTO
                            : ChunkingMode.fromValue(strategy);
        } catch (IllegalArgumentException e) {
            throw new ClientException("不支持的分块策略: " + strategy);
        }
        Map<String, Object> values = new LinkedHashMap<>();
        if (rawConfig != null && !rawConfig.isBlank()) {
            JsonNode root;
            try {
                root =
                        objectMapper
                                .reader()
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .readTree(rawConfig);
            } catch (Exception e) {
                throw new ClientException("分块参数必须是合法的 JSON 对象");
            }
            if (root == null || !root.isObject()) {
                throw new ClientException("分块参数必须是 JSON 对象");
            }
            root.fields()
                    .forEachRemaining(entry ->
                            values.put(entry.getKey(), objectMapper.convertValue(entry.getValue(), Object.class)));
        }
        AdaptiveOptions options = mode.createOptions(values);
        try {
            // 保存补齐默认值后的配置，让详情页展示值与任务实际使用值一致。
            return new Configuration(
                    mode, options, objectMapper.writeValueAsString(options.toConfigMap()));
        } catch (Exception e) {
            throw new IllegalStateException("序列化分块参数失败", e);
        }
    }

    public record Slice(
            String content,
            int start,
            int end,
            String contextHeader,
            int parentIndex,
            String contextBody) {}

    public record Result(
            DocumentExtraction document,
            List<Slice> slices,
            List<Slice> parents,
            AdaptiveSplitter.Diagnostics diagnostics) {}

    public Result splitDocument(DocumentExtraction document, AdaptiveOptions options) {
        var normalized = new ExtractionNormalizer().normalize(document);
        return new AdaptiveSplitter().split(normalized, options, true);
    }
}
