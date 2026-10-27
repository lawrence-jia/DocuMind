package com.documind.console.controller.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Data // 自动生成 getter、setter 等通用样板方法
@Builder // 提供链式调用的 Builder 构造器
@NoArgsConstructor // 生成无参构造函数
@AllArgsConstructor // 生成包含所有字段的全参构造函数
public class SystemSettingsVO {

    // 上传文件大小限制配置
    private UploadSettings upload;

    // RAG 检索管线相关默认配置
    private RagSettings rag;

    // AI 模型相关配置（包含 Embedding 与 Chat 候选集）
    private AISettings ai;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UploadSettings {
        // 单个文件最大允许字节数（单位：字节）
        private Long maxFileSize;

        // 单次 HTTP 请求体最大允许字节数（单位：字节）
        private Long maxRequestSize;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RagSettings {
        // 全局默认的向量空间与维度配置
        private DefaultSettings defaultConfig;

        // 查询重写（Query Rewrite）功能开关
        private QueryRewriteSettings queryRewrite;

        // 对话上下文与会话摘要记忆配置
        private MemorySettings memory;

        // 全局并发限流配置
        private RateLimitSettings rateLimit;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DefaultSettings {
        // 默认全局向量存储集合名称
        private String collectionName;

        // 默认向量嵌入维度（如 1536）
        private Integer dimension;

        // 默认向量相似度度量方式（如 COSINE 余弦距离）
        private String metricType;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QueryRewriteSettings {
        // 是否开启基于大模型的查询改写
        private Boolean enabled;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MemorySettings {
        // 对话保留的历史轮数
        private Integer historyKeepTurns;

        // 是否开启自动总结长会话摘要
        private Boolean summaryEnabled;

        // 触发会话摘要压缩的起始轮次
        private Integer summaryStartTurns;

        // 摘要文本允许的最大字符上限
        private Integer summaryMaxChars;

        // 自动提取的会话标题最大字符长度
        private Integer titleMaxLength;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RateLimitSettings {
        // 全局限流规则
        private GlobalRateLimit global;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GlobalRateLimit {
        // 是否启用全局限流
        private Boolean enabled;

        // 允许的最大并发执行任务数
        private Integer maxConcurrent;

        // 排队等待的最大超时秒数
        private Integer maxWaitSeconds;

        // 信号量或锁的有效租约时间（秒）
        private Integer leaseSeconds;

        // 轮询重试获取执行许可的间隔毫秒数
        private Integer pollIntervalMs;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AISettings {
        // 供应商扩展配置映射表（可为空）
        private Map<String, Object> providers;

        // 对话（Chat）模型组
        private ModelGroup chat;

        // 向量（Embedding）模型组
        private ModelGroup embedding;

        // 重排（Rerank）模型组
        private ModelGroup rerank;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModelGroup {
        // 默认选中的模型 ID
        private String defaultModel;

        // 默认具备深度推理思考链的模型 ID
        private String deepThinkingModel;

        // 供前端下拉框渲染的候选模型列表
        private List<ModelCandidate> candidates;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ModelCandidate {
        // 模型业务唯一标识
        private String id;

        // 模型供应商标识（如 ollama）
        private String provider;

        // 模型在供应商实际名称（如 snowflake-arctic-embed:m-long）
        private String model;

        // 远程服务的完整请求地址
        private String url;

        // 向量维度大小
        private Integer dimension;

        // 排序与调度优先级
        private Integer priority;

        // 是否在前台启用该模型
        private Boolean enabled;

        // 该模型是否支持思维链（Thinking）流式输出
        private Boolean supportsThinking;
    }
}
