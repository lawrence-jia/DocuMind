package com.documind.rag.config;

import com.documind.kb.service.RetrievalPatchService.Kind;

import jakarta.validation.constraints.*;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import java.util.List;

@Data
@Component
@Validated
@ConfigurationProperties(prefix = "rag.chat")
public class RagChatProperties {
    @org.springframework.beans.factory.annotation.Value("${rag.adaptive.enabled:${rag.jev.enabled:false}}")
    private boolean adaptiveEnabled;
    @Min(1) @Max(8192) private int evidenceTokens = 4096;
    // Conservative benchmark defaults. Disable for uncalibrated embedding spaces.
    private boolean adaptiveAllowKnowledge = true;
    private boolean statisticalPassEnabled = true;
    private double fastSimilarity = .65;
    private double fastAgreement = .40;
    private double fastCoverage = .90;
    private double skipL1Similarity = .45;
    private double skipL1Coverage = .80;

    @Min(1) @Max(200) private int topK = 8;
    /** WeKnora 宽进严出粗召回池深度（默认每路召回 30 条送入 RRF 与 Rerank）。 */
    @Min(1) @Max(200) private int embeddingTopK = 30;
    /** 余弦距离越小越相似；对齐 WeKnora vector_threshold=0.20（即 maxDistance=0.80）。 */
    @DecimalMin("0.0") @DecimalMax("2.0") private double maxDistance = 0.80;
    /** 证据正文按 Unicode 码点计预算，不能当成精确 Token 数。 */
    @Min(1) @Max(100_000) private int maxContextChars = 12000;
    @Min(1) @Max(32_768) private int maxOutputTokens = 1024;
    @Min(8192) @Max(1_000_000) private int maxInputBytes = 65536;
    @Min(0) @Max(100) private int historyKeepTurns = 8;
    @Min(0) @Max(100_000) private int maxHistoryChars = 4000;
    @Min(0) @Max(20_000) private int maxSummaryChars = 1600;
    @Min(2) @Max(200) private int summaryStartTurns = 9;
    @Min(1) @Max(5) private int maxSearchQuestions = 3;

    /** Enabled feedback channels; leave empty to reproduce baseline rankings. */
    private List<Kind> feedbackKinds = List.of();

    private boolean retrievalDiagnosticsEnabled;
    private boolean queryRewriteEnabled = true;
    /** 是否在查询改写阶段顺带执行前置意图分流（零额外模型调用）。 */
    private boolean intentRoutingEnabled = true;
    /** 空召回兜底策略：FIXED 返回固定文案，MODEL 由大模型生成温和拒答与建议。 */
    @NotNull private FallbackStrategy fallbackStrategy = FallbackStrategy.FIXED;
    @NotBlank private String fallbackFixedMessage = "知识库暂无足够依据回答这个问题，请尝试补充资料或调整问题。";
    private boolean summaryEnabled = true;

    /** 最终回答生成温度（对齐 WeKnora 默认 0.7）。 */
    @DecimalMin("0.0") @DecimalMax("2.0") private Double temperature = 0.7;

    /** 知识依据策略：STRICT 严格溯源拒答；HYBRID_LABELED 缺失时用通用知识补全并轻量标注；OPEN 优先知识库、缺失时由 LLM 直接补全作答（对齐 WeKnora）。 */
    @NotNull private GroundingMode groundingMode = GroundingMode.STRICT;
    public enum GroundingMode { STRICT, HYBRID_LABELED, OPEN }

    public enum FallbackStrategy { FIXED, MODEL }
    /** WeKnora 加权 RRF 融合参数（默认 k=60，向量权重 0.7，关键词权重 0.3）。 */
    @Min(1) @Max(1000) private int rrfK = 60;
    @DecimalMin("0.0") @DecimalMax("10.0") private double rrfVectorWeight = 0.7;
    @DecimalMin("0.0") @DecimalMax("10.0") private double rrfKeywordWeight = 0.3;
    /** WeKnora 低召回本地关键词查询扩展开关。 */
    private boolean queryExpansionEnabled = true;
    /** WeKnora Rerank 阈值与兜底分数（低于阈值触发降级，仍全军覆没且低于兜底分则拒答）。 */
    @DecimalMin("-10.0") @DecimalMax("10.0") private double rerankThreshold = 0.10;
    @DecimalMin("-10.0") @DecimalMax("10.0") private double rerankFallbackMinScore = 0.08;
    /** 精排 Top-1 锚定保护：当 Cross-Encoder 首名得分与领先优势达标时，防止后续 RRF/权威度加权将其挤出首位。 */
    @DecimalMin("0.0") @DecimalMax("1.0") private double rerankTop1AnchorThreshold = 0.70;
    @DecimalMin("0.0") @DecimalMax("1.0") private double rerankTop1AnchorMargin = 0.08;
    /** 精排动态悬崖截断比例（0 关闭；开启时裁剪低于 topScore * ratio 的尾部噪声，同时保留至少 rerankMinKeep 条保底）。 */
    @DecimalMin("0.0") @DecimalMax("1.0") private double rerankCliffRatio = 0.20;
    @Min(1) @Max(50) private int rerankMinKeep = 2;
    /** 送入 Rerank 模型的单段最大字符数（对齐 WeKnora fitPassages，0 表示不截断）。 */
    @Min(0) @Max(32_000) private int rerankMaxPassageChars = 4000;
    /** 送入 Rerank 的最大候选数（控制 MPS/Cross-Encoder 延迟；补查轮次使用更小候选池）。 */
    @Min(8) @Max(200) private int maxRerankCandidates = 40;
    @Min(4) @Max(200) private int followUpMaxRerankCandidates = 24;
    @Min(1) @Max(50) private int followUpTopK = 5;
    /** WeKnora Rerank 后 MMR 多样性重排（默认 lambda=0.7）。 */
    private boolean mmrEnabled = true;
    @DecimalMin("0.0") @DecimalMax("1.0") private double mmrLambda = 0.70;
    /** SAG2 DPP 多样性开关（A/B 实验默认关闭以与基线 MMR 控制单一变量）。 */
    private boolean dppDiversityEnabled = false;
    private boolean synonymExpansionEnabled = true;
    /** SAG2 多跳桥接词扩展参数。 */
    private boolean multihopExpansionEnabled = true;
    @Min(0) @Max(2) private int multihopMaxHops = 1;
    /** 首轮真实精排（JEV/Rerank）Top-1 分数不低于该阈值且无多子问题时跳过多跳扩展；0 表示关闭门控。 */
    @DecimalMin("0.0") @DecimalMax("1.0") private double multihopSkipThreshold = 0.85;
    @Min(1) @Max(20) private int multihopSeedCount = 5;
    @Min(1) @Max(20) private int multihopTermLimit = 8;
    @Min(1) @Max(200) private int multihopCandidateLimit = 30;
    /** 单次精排前轻量词共现扩展（无额外 Rerank，用于 Direct-Plus 召回二跳候选）。 */
    private boolean preRerankExpansionEnabled = false;
    @Min(1) @Max(20) private int preRerankSeedCount = 3;
    @Min(1) @Max(20) private int preRerankTermLimit = 6;
    @Min(1) @Max(50) private int preRerankCandidateLimit = 12;
    @Min(1) @Max(3600) private int taskTimeoutSeconds = 300;
    @Min(1) @Max(600) private int disconnectGraceSeconds = 60;
    @Min(1) @Max(64) private int sseWriterThreads = 4;
    @Min(16) @Max(1024) private int sseWriterQueueCapacity = 128;
    @Min(1000) @Max(3_600_000) private long recoveryIntervalMs = 60_000;
    @Min(1) @Max(32) private int maxConcurrentTasks = 4;
    @Min(0) @Max(1000) private int maxQueuedTasks = 16;
    @Min(1) @Max(1_000_000) private int maxAnswerChars = 100_000;

    /** P0 有界 Agentic / Direct-Plus 检索（Round 0 预取 + 充分性门控 + 有界 1-Hop 补查）配置。 */
    private boolean agenticRetrievalEnabled = false;
    @Min(0) @Max(3) private int agenticMaxFollowUpRounds = 1;
    @Min(1) @Max(4) private int agenticMaxQueriesPerRound = 2;
    @Min(1) @Max(10) private int agenticMinEvidenceCount = 3;
    @Min(1) @Max(30) private int agenticMaxEvidenceCount = 8;
    @Min(64) @Max(8192) private int agenticGateMaxOutputTokens = 192;
    private String agenticGateModel = "";
    @DecimalMin("0.0") @DecimalMax("2.0") private double agenticFastPathMaxDistance = 0.0;
    private boolean agenticSkipPostFollowUpGate = false;

    /** BRIDGE 两级上下文渲染（Top-r 原文 + 尾部摘要）与时间序重排配置；8 条以内默认关闭，上下文扩到 15+ 时按需开启。 */
    private boolean twoTierRenderingEnabled = false;
    @Min(1) @Max(20) private int twoTierRawSlots = 5;
    @Min(64) @Max(4000) private int twoTierSummaryMaxChars = 480;
    private boolean chronologicalReorderEnabled = true;

    /** 极简 2 工具 Agent（A-RAG 分层搜索/按需精读 + 去重 Set + 重叠度早停）配置。 */
    private boolean minimalAgentEnabled = true;
    @Min(1) @Max(5) private int minimalAgentMaxSteps = 4;
    @DecimalMin("0.1") @DecimalMax("1.0") private double minimalAgentOverlapStopThreshold = 0.90;
    @Min(80) @Max(1000) private int minimalAgentSnippetMaxChars = 360;
    @Min(1) @Max(10) private int minimalAgentMaxReadPerTurn = 3;
    @Min(128) @Max(2048) private int minimalAgentMaxOutputTokens = 256;
    private String minimalAgentModel = "";
    @DecimalMin("0.0") @DecimalMax("2.0") private double minimalAgentFastPathMaxDistance = 0.0;
}
