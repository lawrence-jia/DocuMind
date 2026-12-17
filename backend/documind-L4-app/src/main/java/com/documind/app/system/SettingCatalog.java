package com.documind.app.system;

import com.documind.doc.parser.DocumentParsingProperties;
import com.documind.foundation.exceptions.ClientException;
import com.documind.foundation.http.SafeEndpoint;
import com.documind.kb.config.KnowledgeScheduleProperties;
import com.documind.kb.multimodal.ImageEnrichmentProperties;
import com.documind.kb.service.impl.ChunkEnrichmentProperties;
import com.documind.kb.web.KnowledgeUploadProperties;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.rerank.JevProperties;
import com.documind.repository.resource.ResourceProperties;
import com.documind.kb.service.RetrievalPatchService.Kind;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.*;
import org.springframework.beans.PropertyAccessorFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.util.*;

/** Explicit allowlist. Never enumerate the environment or bind a client-supplied property path. */
final class SettingCatalog {
    record Field(String key, String path, String section, String group, String label,
                 String kind, Object base, Double min, Double max, List<String> choices) {
        Object parse(JsonNode input) {
            if ("readonly".equals(kind)) throw new ClientException(label + " 为部署配置");
            if ("boolean".equals(kind) && input.isBoolean()) return input.booleanValue();
            if (min != null && input.isNumber() && input.asDouble() >= min && input.asDouble() <= max) {
                if ("decimal".equals(kind)) return input.asDouble();
                if (input.isIntegralNumber() && input.canConvertToLong()) return input.longValue();
            }
            if (min == null && !"boolean".equals(kind) && input.isTextual()) {
                String text = input.asText();
                if (text.length() > 4096 || text.contains("${") || text.contains("#{")
                        || text.chars().anyMatch(Character::isISOControl)
                        || ("secret".equals(kind) && text.chars().anyMatch(c -> c < 33 || c > 126)))
                    throw new ClientException(label + " 含有无效字符或过长");
                if (choices.isEmpty() || choices.contains(text)) return text.strip();
            }
            throw new ClientException(label + (min == null ? " 的值无效" : " 的取值范围为 " + min + " 至 " + max));
        }

        Object display(Object value) {
            return key.endsWith(".apiKey") ? !value.toString().isBlank() : value;
        }
    }

    final Map<String, Field> fields = new LinkedHashMap<>();
    private final Set<String> allowedOrigins = new HashSet<>();
    private final Binder binder;
    private final Environment env;
    private final List<String> chatIds;
    private final List<String> rerankIds;
    private String section;

    SettingCatalog(Environment env) {
        this.env = env;
        this.binder = Binder.get(env);
        for (String origin : env.getProperty("documind.settings-allowed-origins", "").split(",")) {
            if (!origin.isBlank()) allowedOrigins.add(origin.strip());
        }
        var ai = binder.bindOrCreate("ai", AiModelProperties.class);
        chatIds = ai.getChat().getCandidates().stream().map(AiModelProperties.ChatModelCandidate::getId).toList();
        rerankIds = ai.getRerank().getCandidates().stream().map(AiModelProperties.ModelCandidate::getId).toList();
        models(ai);
        chat();
        execution();
        documents();
    }

    private void models(AiModelProperties ai) {
        section = "模型";
        var jev = binder.bindOrCreate("rag.jev", JevProperties.class);
        group("JEV 证据判定", "rag.jev", jev,
                "enabled=启用JEV model=模型名称 protocol=请求协议 reasoningEffort=推理强度 " +
                "url=服务地址 apiKey=API密钥 timeoutSeconds=请求超时（秒）:5:3600 batchSize=单批条数:1:50");
        group("JEV 合批", "rag.jev", jev,
                "crossUserBatchEnabled=启用跨请求合批 isolationDomain=隔离域 " +
                "crossUserBatchMinSize=最小批量:1:50 crossUserBatchMaxSize=最大批量:1:50 " +
                "crossUserBatchMaxChars=每批字符上限:1:2000000 crossUserBatchQueueCapacity=队列容量:1:65536 " +
                "crossUserBatchMinWaitMs=最短等待（毫秒）:0:1000 crossUserBatchMaxWaitMs=最长等待（毫秒）:0:1000");
        group("对话模型", "ai.chat", ai.getChat(), "defaultModel=默认对话模型 visionModel=视觉模型");
        int index = 0;
        for (var candidate : ai.getChat().getCandidates()) {
            candidate("chat", chatIds.size(), candidate.getId(), index++, candidate,
                    "enabled=启用模型 model=模型名称 url=服务地址 apiKey=API密钥 protocol=请求协议:fixed " +
                    "supportsImages=支持图片 maxTokensField=输出上限字段 connectTimeoutSeconds=连接超时（秒）:1:3600 " +
                    "readTimeoutSeconds=读取超时（秒）:1:3600 callTimeoutSeconds=调用超时（秒）:1:3600 " +
                    "maxEventBytes=单事件上限（字节）:1024:1048576 maxResponseBytes=总响应上限（字节）:1024:67108864");
        }
        for (String kind : List.of("rerank", "embedding")) {
            boolean vector = "embedding".equals(kind);
            var models = vector ? ai.getEmbedding() : ai.getRerank();
            group(vector ? "向量模型" : "重排模型", "ai." + kind, models,
                    vector ? "defaultModel=默认向量模型:fixed" : "defaultModel=默认重排模型");
            index = 0;
            for (var candidate : models.getCandidates()) {
                candidate(kind, models.getCandidates().size(), candidate.getId(), index++, candidate,
                        (vector ? "enabled=启用模型:fixed model=模型名称:fixed dimension=向量维度:fixed " :
                                "enabled=启用模型 model=模型名称 dimension=向量维度:fixed ") +
                        "provider=服务提供方:fixed url=服务地址 apiKey=API密钥 priority=优先级:fixed supportsThinking=支持思考:fixed");
            }
        }
        group("向量批处理", "ai", ai,
                "embeddingMaxConcurrent=并发上限:1:128 embeddingBatchSize=单批条数:1:2048 embeddingBatchMaxChars=每批字符上限:1:2000000 " +
                "embeddingDynamicBatchEnabled=动态合批 embeddingBatchIsolationMode=隔离模式 " +
                "embeddingDynamicBatchMinSize=最小批量:1:2048 embeddingDynamicBatchMaxSize=最大批量:1:2048 " +
                "embeddingDynamicBatchMinWaitMs=最短等待（毫秒）:0:1000 embeddingDynamicBatchMaxWaitMs=最长等待（毫秒）:0:1000 " +
                "embeddingDynamicBatchQueueCapacity=队列容量:1:65536");
    }

    private void candidate(String kind, int count, String id, int index, Object bean, String spec) {
        String label = switch (kind) { case "chat" -> "对话"; case "rerank" -> "重排"; default -> "向量"; };
        group(count == 1 ? label + "模型" : label + " · " + id, "ai." + kind + "." + id, "ai." + kind + ".candidates[" + index + "]",
                bean, "id=模型标识:fixed " + spec);
    }

    private void chat() {
        var p = binder.bindOrCreate("rag.chat", RagChatProperties.class);
        p.setAdaptiveEnabled(env.getProperty("rag.adaptive.enabled", Boolean.class,
                env.getProperty("rag.jev.enabled", Boolean.class, p.isAdaptiveEnabled())));
        section = "检索";
        group("召回与融合", "rag.chat", p,
                "topK=最终召回条数 embeddingTopK=向量召回条数 maxDistance=最大向量距离 rrfK=RRF平滑系数 " +
                "rrfVectorWeight=向量权重 rrfKeywordWeight=关键词权重 retrievalDiagnosticsEnabled=检索诊断");
        for (Kind kind : Kind.values()) {
            String key = "rag.chat.feedbackKinds." + kind.name();
            String label = switch (kind) {
                case question -> "问题反馈";
                case interval -> "区间反馈";
                case wiki -> "知识条目反馈";
            };
            fields.put(key, new Field(key, "rag.chat.feedback-kinds", section, "反馈召回", label, "boolean",
                    p.getFeedbackKinds().contains(kind), null, null, List.of()));
        }
        group("自适应检索", "rag.chat", p,
                "adaptiveEnabled=启用自适应 adaptiveAllowKnowledge=允许知识补充 statisticalPassEnabled=统计放行 " +
                "fastSimilarity=快路径相似度 fastAgreement=快路径一致度 fastCoverage=快路径覆盖率 " +
                "skipL1Similarity=跳过一级判定相似度 skipL1Coverage=跳过一级判定覆盖率");
        group("查询改写与扩展", "rag.chat", p,
                "queryRewriteEnabled=查询改写 intentRoutingEnabled=意图路由 maxSearchQuestions=最多检索问题数 " +
                "queryExpansionEnabled=查询扩展 synonymExpansionEnabled=同义词扩展 preRerankExpansionEnabled=重排前扩展 " +
                "preRerankSeedCount=扩展种子数 preRerankTermLimit=扩展词上限 preRerankCandidateLimit=扩展候选上限");
        group("多跳检索", "rag.chat", p,
                "multihopExpansionEnabled=多跳扩展 multihopMaxHops=最大跳数 multihopSkipThreshold=跳过阈值 " +
                "multihopSeedCount=种子数 multihopTermLimit=扩展词上限 multihopCandidateLimit=候选上限");
        group("重排与多样性", "rag.chat", p,
                "rerankThreshold=重排阈值 rerankFallbackMinScore=兜底最低分 rerankTop1AnchorThreshold=首条锚定阈值 " +
                "rerankTop1AnchorMargin=首条锚定分差 rerankCliffRatio=分数断崖比例 rerankMinKeep=最少保留条数 " +
                "rerankMaxPassageChars=单段字符上限 maxRerankCandidates=重排候选上限 followUpMaxRerankCandidates=追问重排上限 " +
                "followUpTopK=追问召回条数 mmrEnabled=启用MMR mmrLambda=MMR相关性权重 dppDiversityEnabled=启用DPP多样性");
        section = "回答与记忆";
        group("生成与兜底", "rag.chat", p,
                "temperature=生成温度 groundingMode=知识依据策略 maxOutputTokens=输出Token上限 maxInputBytes=输入字节上限 " +
                "maxAnswerChars=回答字符上限 fallbackStrategy=兜底策略 fallbackFixedMessage=固定兜底文案");
        group("上下文与历史", "rag.chat", p,
                "historyKeepTurns=保留历史轮数 maxHistoryChars=历史字符上限 summaryEnabled=会话摘要 summaryStartTurns=摘要起始轮数 " +
                "maxSummaryChars=摘要字符上限 maxContextChars=上下文字符上限 evidenceTokens=证据Token预算 " +
                "chronologicalReorderEnabled=按时间重排 twoTierRenderingEnabled=双层渲染 twoTierRawSlots=原文槽位 twoTierSummaryMaxChars=分层摘要字符上限");
        group("多轮检索", "rag.chat", p,
                "agenticRetrievalEnabled=启用多轮检索 agenticMaxFollowUpRounds=追问轮数上限 agenticMaxQueriesPerRound=每轮查询上限 " +
                "agenticMinEvidenceCount=最少证据数 agenticMaxEvidenceCount=最多证据数 agenticGateMaxOutputTokens=判定Token上限 " +
                "agenticGateModel=判定模型 agenticFastPathMaxDistance=快路径最大距离 agenticSkipPostFollowUpGate=跳过追问后判定");
        group("轻量智能体", "rag.chat", p,
                "minimalAgentEnabled=启用轻量智能体 minimalAgentMaxSteps=最大步数 minimalAgentOverlapStopThreshold=重叠停止阈值 " +
                "minimalAgentSnippetMaxChars=片段字符上限 minimalAgentMaxReadPerTurn=每轮读取上限 minimalAgentMaxOutputTokens=输出Token上限 " +
                "minimalAgentModel=推理模型 minimalAgentFastPathMaxDistance=快路径最大距离");
        section = "并发与超时";
        group("问答任务", "rag.chat", p,
                "maxConcurrentTasks=并发任务上限 maxQueuedTasks=排队任务上限 taskTimeoutSeconds=任务超时（秒） " +
                "disconnectGraceSeconds=断线保留（秒） sseWriterThreads=SSE写入线程数 sseWriterQueueCapacity=SSE写入队列容量 recoveryIntervalMs=回收周期（毫秒）");
    }

    private void execution() {
        String limits = "资源限流";
        number(limits, "rag.limits.database", "数据库并发", 6, 1, 128);
        number(limits, "rag.limits.jev", "JEV并发", 4, 1, 128);
        number(limits, "rag.limits.chat", "对话并发", 4, 1, 128);
        number(limits, "rag.limits.embedding", "向量并发", 4, 1, 128);
        number(limits, "rag.limits.queue", "等待队列容量", 8, 0, 1024);
        number(limits, "rag.limits.wait-ms", "等待超时（毫秒）", 1500, 1, 300000);
        flag(limits, "rag.limits.shared-model", "共享模型并发池", false);
        String trace = "链路写入";
        flag(trace, "rag.trace.async-enabled", "异步写入", true);
        number(trace, "rag.trace.batch-size", "写入批量", 64, 1, 4096);
        number(trace, "rag.trace.flush-interval-ms", "刷新间隔（毫秒）", 200, 10, 60000);
        number(trace, "rag.trace.queue-capacity", "队列容量", 4096, 1, 65536);
    }

    private void number(String title, String key, String label, int fallback, double min, double max) {
        fields.put(key, new Field(key, key, section, title, label, "integer",
                env.getProperty(key, Integer.class, fallback), min, max, List.of()));
    }

    private void flag(String title, String key, String label, boolean fallback) {
        fields.put(key, new Field(key, key, section, title, label, "boolean",
                env.getProperty(key, Boolean.class, fallback), null, null, List.of()));
    }

    private void documents() {
        section = "文档处理";
        group("上传与解析", "rag.kb.upload", binder.bindOrCreate("rag.kb.upload", KnowledgeUploadProperties.class),
                "maxConcurrent=并发上传上限:1:64 leaseSeconds=上传租期（秒）:30:86400");
        var parsing = binder.bindOrCreate("rag.document.parsing", DocumentParsingProperties.class);
        group("上传与解析", "rag.document.parsing", parsing,
                "maxChars=字符上限:1:50000000 timeoutSeconds=解析超时（秒）:1:3600 workers=工作线程:1:64 queueCapacity=队列容量:1:1024 " +
                "address=解析服务地址:fixed tls=加密连接:fixed apiKey=解析服务密钥:fixed builtinRevision=内置解析版本:fixed " +
                "serviceTimeoutSeconds=服务超时（秒）:1:3600 maxFileBytes=文件字节上限:1:1073741824 maxResponseBytes=响应字节上限:1:536870912");
        group("增强解析", "rag.document.parsing.enhanced", parsing.getEnhanced(),
                "provider=提供方:fixed endpoint=服务地址:fixed apiKey=API密钥 model=模型名称 protocol=请求协议:fixed revision=修订版本:fixed");
        group("分块增强", "rag.document.enrichment", binder.bindOrCreate("rag.document.enrichment", ChunkEnrichmentProperties.class),
                "summary=生成摘要 questions=生成问题 autoTag=自动打标 allowNewTags=允许新标签 modelId=增强模型 " +
                "maxTags=标签上限:1:100 questionsPerChunk=每块问题数:1:50 maxInputChars=输入字符上限:1:1000000 " +
                "leaseSeconds=任务租期（秒）:1:86400 maxAttempts=最大尝试次数:1:20 finalizationTimeoutSeconds=结束超时（秒）:1:604800");
        group("图片与多模态", "rag.document.multimodal", binder.bindOrCreate("rag.document.multimodal", ImageEnrichmentProperties.class),
                "enabled=启用图片增强 modelId=视觉模型 maxRetries=重试上限:0:20 timeoutSeconds=超时（秒）:1:7200 " +
                "maxOutputTokens=输出Token上限:1:131072 maxOutputChars=输出字符上限:1:2000000 ocrLanguage=OCR语言");
        group("知识库调度", "rag.kb.schedule", binder.bindOrCreate("rag.kb.schedule", KnowledgeScheduleProperties.class),
                "scanDelayMs=扫描间隔（毫秒）:1000:86400000 lockSeconds=锁持有（秒）:1:86400 batchSize=扫描批量:1:1000 " +
                "minIntervalSeconds=最短间隔（秒）:1:86400 runningTimeoutMinutes=运行超时（分钟）:1:10080 refreshWorkers=刷新线程:1:64 " +
                "refreshQueueCapacity=刷新队列容量:1:10000 shutdownWaitSeconds=停机等待（秒）:1:300 cleanupBatchSize=清理批量:1:1000 " +
                "cleanupRetrySeconds=清理重试（秒）:1:86400 cleanupClaimSeconds=清理租期（秒）:1:86400 cleanupRescanSeconds=清理复扫（秒）:1:604800");
        number("分块增强", "rag.document.enrichment.poll-ms", "轮询间隔（毫秒）", 15000, 1000, 86400000);
        number("图片与多模态", "rag.document.multimodal.dispatch-delay-ms", "调度间隔（毫秒）", 5000, 1000, 86400000);
        number("知识库调度", "rag.kb.schedule.cleanup-scan-delay-ms", "文件清理扫描（毫秒）", 60000, 1000, 86400000);
        number("知识库调度", "rag.document.index-cleanup-ms", "索引清理扫描（毫秒）", 60000, 1000, 86400000);
        group("资源保留", "rag.resources", binder.bindOrCreate("rag.resources", ResourceProperties.class),
                "orphanGraceMinutes=无引用资源保留（分钟）:fixed temporaryHours=临时资源保留（小时）:fixed");
        number("资源保留", "rag.resources.cleanup-delay-ms", "清理扫描间隔（毫秒）", 60000, 1000, 86400000);
    }

    private void group(String title, String prefix, Object bean, String spec) {
        group(title, prefix, prefix, bean, spec);
    }

    // Entries are field=label, optionally followed by :fixed or :min:max.
    private void group(String title, String prefix, String binding, Object bean, String spec) {
        var wrapper = PropertyAccessorFactory.forBeanPropertyAccess(bean);
        for (String part : spec.split(" ")) {
            String[] item = part.split("[=:]");
            String name = item[0], key = prefix + "." + name;
            String path = binding + "." + name.replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT);
            Object base = Optional.ofNullable(wrapper.getPropertyValue(name)).orElse("");
            if (base instanceof Enum<?> value) base = value.name();
            if (("url".equals(name) || "endpoint".equals(name)) && !base.toString().isEmpty()
                    && !safeUrl(base.toString())) {
                base = Objects.toString(SafeEndpoint.origin(base.toString()), "");
                if ("url".equals(name)) item = new String[]{name, item[1], "fixed"};
            }
            List<String> choices = switch (name) {
                case "protocol" -> List.of("systemone", "openai-chat");
                case "reasoningEffort" -> List.of("", "none", "minimal", "low", "medium", "high", "xhigh");
                case "maxTokensField" -> List.of("max_tokens", "max_completion_tokens");
                case "embeddingBatchIsolationMode" -> List.of("USER", "SHARED");
                case "defaultModel" -> {
                    if ("ai.chat".equals(prefix)) yield chatIds;
                    var ids = new ArrayList<>(rerankIds);
                    ids.add(0, "");
                    yield ids;
                }
                case "visionModel", "minimalAgentModel", "agenticGateModel", "modelId" -> {
                    var ids = new ArrayList<>(chatIds);
                    ids.add(0, "");
                    yield ids;
                }
                case "fallbackStrategy" -> List.of("FIXED", "MODEL");
                case "groundingMode" -> List.of("STRICT", "HYBRID_LABELED", "OPEN");
                default -> List.of();
            };
            String kind = item.length == 3 ? "readonly" : "apiKey".equals(name) ? "secret"
                    : base instanceof Boolean ? "boolean" : base instanceof Double ? "decimal"
                    : base instanceof Number ? "integer" : choices.isEmpty() ? "text" : "select";
            Double min = null, max = null;
            if (item.length == 4) {
                min = Double.valueOf(item[2]);
                max = Double.valueOf(item[3]);
            } else if (base instanceof Number && !"readonly".equals(kind)) {
                try {
                    var f = bean.getClass().getDeclaredField(name);
                    min = f.isAnnotationPresent(Min.class) ? f.getAnnotation(Min.class).value()
                            : f.isAnnotationPresent(DecimalMin.class) ? Double.parseDouble(f.getAnnotation(DecimalMin.class).value()) : 0d;
                    max = f.isAnnotationPresent(Max.class) ? f.getAnnotation(Max.class).value()
                            : f.isAnnotationPresent(DecimalMax.class) ? Double.parseDouble(f.getAnnotation(DecimalMax.class).value()) : 1d;
                } catch (NoSuchFieldException e) {
                    throw new IllegalStateException(key, e);
                }
            }
            fields.put(key, new Field(key, path, section, title, item[1], kind, base, min, max, choices));
        }
    }

    private static boolean safeUrl(String url) {
        try {
            URI uri = URI.create(url);
            return ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getHost() != null && uri.getPort() <= 65535 && uri.getPort() != 0
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException e) { return false; }
    }

    Map<String, Object> resolve(Map<String, JsonNode> overrides) {
        Map<String, Object> values = new LinkedHashMap<>();
        fields.forEach((key, field) -> values.put(key, field.base()));
        overrides.forEach((key, node) -> {
            Field field = fields.get(key);
            if (field == null || node == null || node.isNull()) throw new ClientException("不支持的配置项，请刷新页面");
            values.put(key, field.parse(node));
        });
        if (overrides.isEmpty()) return values;
        for (String key : overrides.keySet()) {
            if (!key.endsWith(".url")) continue;
            String url = values.get(key).toString();
            String origin = SafeEndpoint.origin(url);
            String original = SafeEndpoint.origin(fields.get(key).base().toString());
            if (!safeUrl(url) || (!Objects.equals(original, origin) && !allowedOrigins.contains(origin)))
                throw new ClientException("服务地址须使用原服务来源或部署允许的来源，且不能包含凭证、查询或片段");
            String secret = key.substring(0, key.length() - 3) + "apiKey";
            if (!Objects.equals(original, origin) && !values.get(secret).toString().isEmpty()
                    && fields.get(secret).base().equals(values.get(secret)))
                throw new ClientException("切换服务来源时请同时替换或清空密钥");
        }
        order(values, "rag.jev.crossUserBatchMinSize", "rag.jev.crossUserBatchMaxSize");
        order(values, "rag.jev.crossUserBatchMinWaitMs", "rag.jev.crossUserBatchMaxWaitMs");
        order(values, "ai.embeddingDynamicBatchMinSize", "ai.embeddingDynamicBatchMaxSize");
        order(values, "ai.embeddingDynamicBatchMinWaitMs", "ai.embeddingDynamicBatchMaxWaitMs");
        order(values, "rag.trace.batch-size", "rag.trace.queue-capacity");
        order(values, "rag.chat.agenticMinEvidenceCount", "rag.chat.agenticMaxEvidenceCount");
        if (Boolean.TRUE.equals(values.get("rag.jev.enabled"))) {
            required(values, "rag.jev.url");
            required(values, "rag.jev.model");
        }
        if (Boolean.TRUE.equals(values.get("rag.jev.crossUserBatchEnabled")) && !"systemone".equals(values.get("rag.jev.protocol")))
            throw new ClientException("JEV 跨请求合批仅支持 systemone 协议");
        required(values, "rag.chat.fallbackFixedMessage");
        for (String id : chatIds) {
            String prefix = "ai.chat." + id;
            order(values, prefix + ".maxEventBytes", prefix + ".maxResponseBytes");
            if (Boolean.TRUE.equals(values.get(prefix + ".enabled"))) {
                required(values, prefix + ".url");
                required(values, prefix + ".model");
            }
        }
        String rerankId = values.get("ai.rerank.defaultModel").toString();
        if (!rerankId.isBlank() && overrides.containsKey("ai.rerank.defaultModel")
                && !Boolean.TRUE.equals(values.get("ai.rerank." + rerankId + ".enabled")))
            throw new ClientException("默认重排模型需要选择已启用的候选模型");
        for (String id : rerankIds) {
            String prefix = "ai.rerank." + id;
            if (Boolean.TRUE.equals(values.get(prefix + ".enabled"))) {
                required(values, prefix + ".url");
                required(values, prefix + ".model");
            }
        }
        for (String key : List.of("ai.chat.defaultModel", "ai.chat.visionModel", "rag.chat.minimalAgentModel",
                "rag.chat.agenticGateModel", "rag.document.enrichment.modelId", "rag.document.multimodal.modelId")) {
            String id = values.get(key).toString();
            if (id.isBlank()) continue;
            if (!Boolean.TRUE.equals(values.get("ai.chat." + id + ".enabled")))
                throw new ClientException(fields.get(key).label() + " 需要选择已启用的对话模型");
            if (("ai.chat.visionModel".equals(key) || "rag.document.multimodal.modelId".equals(key))
                    && !Boolean.TRUE.equals(values.get("ai.chat." + id + ".supportsImages")))
                throw new ClientException("视觉模型需要启用图片支持");
        }
        String lang = values.get("rag.document.multimodal.ocrLanguage").toString();
        if (overrides.containsKey("rag.document.multimodal.ocrLanguage") && !lang.matches("[a-zA-Z0-9_+]{1,100}"))
            throw new ClientException("OCR 语言请使用语言代码，如 chi_sim+eng");
        return values;
    }

    void validateDestinationChange(Map<String, JsonNode> previous, Map<String, JsonNode> next) {
        var before = resolve(previous);
        var after = resolve(next);
        for (String key : fields.keySet()) {
            if (!key.endsWith(".url")) continue;
            String secret = key.substring(0, key.length() - 3) + "apiKey";
            if (!Objects.equals(SafeEndpoint.origin(before.get(key).toString()), SafeEndpoint.origin(after.get(key).toString()))
                    && !after.get(secret).toString().isBlank() && after.get(secret).equals(before.get(secret)))
                throw new ClientException("切换服务来源时请同时替换或清空密钥");
        }
    }

    private void required(Map<String, Object> values, String key) {
        if (values.get(key).toString().isBlank()) throw new ClientException(fields.get(key).label() + " 不能为空");
    }

    private void order(Map<String, Object> values, String low, String high) {
        if (((Number) values.get(low)).doubleValue() > ((Number) values.get(high)).doubleValue())
            throw new ClientException(fields.get(low).label() + " 不能大于 " + fields.get(high).label());
    }

    // Spring replaces entire indexed lists. Include unchanged siblings when overriding a candidate.
    Map<String, Object> properties(Map<String, JsonNode> overrides) {
        var values = resolve(overrides);
        var props = new LinkedHashMap<String, Object>();
        var lists = new HashSet<String>();
        for (String key : overrides.keySet()) {
            String path = fields.get(key).path();
            if (path.contains(".candidates[")) lists.add(path.substring(0, path.indexOf('[')));
            props.put(path, values.get(key));
            if ("rag.chat.adaptiveEnabled".equals(key)) props.put("rag.adaptive.enabled", values.get(key));
        }
        for (Field f : fields.values()) {
            if (f.path().contains(".candidates[") && lists.contains(f.path().substring(0, f.path().indexOf('['))))
                props.putIfAbsent(f.path(), f.base());
        }
        if (props.containsKey("rag.chat.feedback-kinds")) {
            var kinds = Arrays.stream(Kind.values()).map(Kind::name)
                    .filter(name -> Boolean.TRUE.equals(values.get("rag.chat.feedbackKinds." + name))).toList();
            props.put("rag.chat.feedback-kinds", String.join(",", kinds));
        }
        return props;
    }
}
