package com.documind.doc.chunk.blockaware;

import com.documind.foundation.exceptions.ClientException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.*;

/** 知识库直切的统一入口：上传、编辑、执行共用同一套参数解析与校验。 长度按 Unicode 码点计数（中文、英文、emoji 均按字符处理），不是 Token 数。 */
@Service
@RequiredArgsConstructor
public class DocumentChunkingService {
    private final ObjectMapper objectMapper;

    public record Configuration(ChunkingMode mode, ChunkingOptions options, String json) {}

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
            Set<String> allowed = mode.getDefaultConfig().keySet();
            root.fields()
                    .forEachRemaining(
                            entry -> {
                                String key = entry.getKey();
                                JsonNode value = entry.getValue();
                                if (!allowed.contains(key)) {
                                    throw new ClientException("当前分块策略不支持参数: " + key);
                                }
                                if (mode != ChunkingMode.FIXED_SIZE
                                        && mode != ChunkingMode.STRUCTURE_AWARE) {
                                    values.put(key, objectMapper.convertValue(value, Object.class));
                                    return;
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
            String contextBody) {
        public Slice(String content, int start, int end, String contextHeader, int parentIndex) {
            this(content, start, end, contextHeader, parentIndex, "");
        }

        public Slice(String content, int start, int end, String contextHeader) {
            this(content, start, end, contextHeader, -1, "");
        }
    }

    public record Result(
            com.documind.doc.parser.DocumentExtraction document,
            List<Slice> slices,
            List<Slice> parents,
            AdaptiveSplitter.Diagnostics diagnostics) {
        public Result(com.documind.doc.parser.DocumentExtraction document, List<Slice> slices) {
            this(document, slices, List.of(), null);
        }
    }

    public List<String> split(String text, ChunkingOptions options) {
        return splitDocument(
                        new com.documind.doc.parser.DocumentExtraction(
                                com.documind.doc.parser.TextCleanupUtil.cleanup(
                                        text == null
                                                ? ""
                                                : text.replace("\r\n", "\n").replace('\r', '\n')),
                                "",
                                Map.of(),
                                List.of(),
                                List.of()),
                        options)
                .slices()
                .stream()
                .map(Slice::content)
                .toList();
    }

    /**
     * Clean through mapped edits, then protect source-backed regions and retain original offsets.
     */
    public Result splitDocument(
            com.documind.doc.parser.DocumentExtraction document, ChunkingOptions options) {
        var normalized = new com.documind.doc.parser.ExtractionNormalizer().normalize(document);
        String text = normalized.markdown();
        if (options instanceof AdaptiveOptions adaptive)
            return new AdaptiveSplitter().split(normalized, adaptive, true);
        if (text.isBlank()) return new Result(normalized, List.of());
        int[] chars = text.codePoints().toArray();
        if (options instanceof FixedSizeOptions fixed && fixed.chunkSize() == -1)
            return new Result(normalized, List.of(new Slice(text, 0, chars.length, "")));
        int target =
                options instanceof FixedSizeOptions fixed
                        ? fixed.chunkSize()
                        : ((TextBoundaryOptions) options).targetChars();
        int overlap =
                options instanceof FixedSizeOptions fixed
                        ? fixed.overlapSize()
                        : ((TextBoundaryOptions) options).overlapChars();
        var protectedRegions = ProtectedContent.regions(text);
        var chunks = new ArrayList<Slice>();
        for (int start = 0; start < chars.length; ) {
            int end =
                    options instanceof TextBoundaryOptions boundary
                            ? boundaryEnd(chars, start, boundary)
                            : Math.min(chars.length, start + target);
            String header = "";
            for (var region : protectedRegions) {
                if (!region.header().isEmpty() && region.start() <= start && start < region.end()) {
                    header = start == region.start() ? "" : region.header();
                    end = tableBoundary(chars, start, region, target);
                } else if (region.start() < end && end < region.end()) {
                    end = region.start() > start ? region.start() : region.end();
                }
            }
            int cap =
                    Math.min(
                            chars.length,
                            start
                                    + ProtectedContent.MAXIMUM
                                    - header.codePointCount(0, header.length()));
            if (end > cap) {
                end = cap;
                // Oversized protected tables split on row boundaries and carry the header forward.
                for (int i = end - 1; i > start; i--)
                    if (chars[i] == '\n') {
                        end = i + 1;
                        break;
                    }
            }
            if (end <= start) throw new ClientException("表格表头超过切片上限，请减小表头");
            String content = new String(chars, start, end - start);
            if (!content.isBlank()) chunks.add(new Slice(content, start, end, header));
            if (end == chars.length) break;
            int next = Math.max(start + 1, end - overlap);
            // Atomic regions cannot be partially copied into overlap.
            for (var region : protectedRegions)
                if (region.start() < next && next < region.end())
                    next = region.end() <= end ? region.end() : end;
            start = next;
        }
        return new Result(normalized, List.copyOf(chunks));
    }

    /** WeKnora header tracker semantics: split between rows and attach table headers as context. */
    private int tableBoundary(int[] chars, int start, ProtectedContent.Region region, int target) {
        int headerSize = region.header().codePointCount(0, region.header().length());
        int budget = Math.max(1, target - (start > region.start() ? headerSize : 0));
        int desired = Math.min(region.end(), start + budget);
        int minimum =
                start == region.start()
                        ? Math.min(region.end(), region.start() + headerSize + 1)
                        : start + 1;
        desired = Math.max(desired, minimum);
        if (desired >= region.end()) return region.end();
        for (int n = desired - 1; n >= minimum - 1; n--) if (chars[n] == '\n') return n + 1;
        // A row can exceed the soft budget but is kept whole up to the absolute protection cap.
        for (int n = desired; n < region.end(); n++) if (chars[n] == '\n') return n + 1;
        return region.end();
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
            int rank =
                    previous == '\n' && next == '#'
                            ? 0
                            : previous == '\n' && end > 1 && chars[end - 2] == '\n'
                                    ? 0
                                    : previous == '\n'
                                            ? 1
                                            : "。！？.!?；;".indexOf(previous) >= 0 ? 2 : 3;
            if (rank < 3
                    && (rank < bestRank
                            || rank == bestRank
                                    && Math.abs(end - target) < Math.abs(best - target))) {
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
