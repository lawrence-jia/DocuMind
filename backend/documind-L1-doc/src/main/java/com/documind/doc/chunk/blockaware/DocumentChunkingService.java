package com.documind.doc.chunk.blockaware;

import com.documind.doc.parser.TextCleanupUtil;
import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 知识库直切的统一入口：上传、编辑、执行共用同一套参数解析与校验。
 * 长度按 Unicode 码点计数（中文、英文、emoji 均按字符处理），不是 Token 数。
 */
@Service
@RequiredArgsConstructor
public class DocumentChunkingService {
    private final ObjectMapper objectMapper;

    public record Configuration(ChunkingMode mode, ChunkingOptions options, String json) { }

    public Configuration resolve(String strategy, String rawConfig) {
        ChunkingMode mode;
        try {
            // 兼容旧文档未填写策略的情况；显式填写的未知策略必须报错。
            mode = strategy == null || strategy.isBlank() ? ChunkingMode.FIXED_SIZE : ChunkingMode.fromValue(strategy);
        } catch (IllegalArgumentException e) {
            throw new ClientException("不支持的分块策略: " + strategy);
        }
        Map<String, Object> values = new LinkedHashMap<>();
        if (rawConfig != null && !rawConfig.isBlank()) {
            JsonNode root;
            try {
                root = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(rawConfig);
            } catch (Exception e) {
                throw new ClientException("分块参数必须是合法的 JSON 对象");
            }
            if (root == null || !root.isObject()) {
                throw new ClientException("分块参数必须是 JSON 对象");
            }
            Set<String> allowed = mode.getDefaultConfig().keySet();
            root.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (!allowed.contains(key)) {
                    throw new ClientException("当前分块策略不支持参数: " + key);
                }
                if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                    throw new ClientException("分块参数 " + key + " 必须是整数");
                }
                values.put(key, value.intValue());
            });
        }
        ChunkingOptions options = mode.createOptions(values);
        try {
            // 保存补齐默认值后的配置，让详情页展示值与任务实际使用值一致。
            return new Configuration(mode, options, objectMapper.writeValueAsString(options.toConfigMap()));
        } catch (Exception e) {
            throw new IllegalStateException("序列化分块参数失败", e);
        }
    }

    public List<String> split(String text, ChunkingOptions options) {
        String normalized = TextCleanupUtil.cleanup(text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n'));
        if (normalized.isBlank()) return List.of();
        if (options instanceof FixedSizeOptions fixed && fixed.chunkSize() == -1) {
            return List.of(normalized);
        }
        // 码点数组使滑动窗口不会从 UTF-16 代理对中间截断 emoji。
        int[] chars = normalized.codePoints().toArray();
        int target = options instanceof FixedSizeOptions fixed ? fixed.chunkSize() : ((TextBoundaryOptions) options).targetChars();
        int overlap = options instanceof FixedSizeOptions fixed ? fixed.overlapSize() : ((TextBoundaryOptions) options).overlapChars();
        List<String> chunks = new ArrayList<>();
        for (int start = 0; start < chars.length;) {
            int end;
            if (options instanceof TextBoundaryOptions boundary) {
                end = boundaryEnd(chars, start, boundary);
            } else {
                end = (int) Math.min(chars.length, (long) start + target);
            }
            String chunk = new String(chars, start, end - start);
            if (!chunk.isBlank()) chunks.add(chunk);
            if (end == chars.length) break;
            // 参数和 boundaryEnd 都保证 end-start > overlap，因此循环必然前进。
            start = end - overlap;
        }
        return chunks;
    }

    /** 优先在标题/空行处断开，其次换行、句末；没有边界的超长单段按目标长度硬切。 */
    private int boundaryEnd(int[] chars, int start, TextBoundaryOptions options) {
        int max = (int) Math.min(chars.length, (long) start + options.maxChars());
        if (max == chars.length) return max;
        int target = start + options.targetChars();
        int min = start + Math.max(options.minChars(), options.overlapChars() + 1);
        int best = -1;
        int bestRank = Integer.MAX_VALUE;
        for (int end = min; end <= max; end++) {
            int previous = chars[end - 1];
            int next = chars[end];
            int rank = previous == '\n' && next == '#' ? 0
                    : previous == '\n' && end > 1 && chars[end - 2] == '\n' ? 0
                    : previous == '\n' ? 1
                    : "。！？.!?；;".indexOf(previous) >= 0 ? 2 : 3;
            if (rank < 3 && (rank < bestRank || rank == bestRank && Math.abs(end - target) < Math.abs(best - target))) {
                best = end;
                bestRank = rank;
            }
        }
        int end = best == -1 ? target : best;
        // 尾块太短时，把当前边界向前挪，给尾块留下 minChars；重叠也计入尾块长度。
        if (chars.length - end + options.overlapChars() < options.minChars()) {
            int adjusted = chars.length + options.overlapChars() - options.minChars();
            if (adjusted >= min && adjusted <= max) end = adjusted;
        }
        return end;
    }
}
