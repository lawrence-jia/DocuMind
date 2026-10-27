package com.documind.console.controller;

import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.console.controller.vo.SystemSettingsVO;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.repository.vector.config.RagVectorProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@RestController // 声明为 Spring REST 控制器，方法返回值默认序列化为 JSON
@RequiredArgsConstructor // 自动生成包含所有 final 字段的构造函数以完成依赖注入
public class ConsoleSettingsController {

    // 自动注入 application.yml 中配置的 AI 模型属性
    private final AiModelProperties aiModelProperties;

    // 可选注入底层向量库属性（未配置时优雅降级为 null）
    @Autowired(required = false)
    private RagVectorProperties ragVectorProperties;

    @GetMapping("/rag/settings") // 映射 GET /rag/settings 请求，供前端 settingsService.ts 调用
    public Result<SystemSettingsVO> getSettings() {
        // 读取向量库配置的维度，若未配置则回退到系统默认的 1536 维
        int dimension = ragVectorProperties != null ? ragVectorProperties.getDimension() : 1536;

        // 声明存放转换为前端 VO 格式的模型候选列表
        List<SystemSettingsVO.ModelCandidate> embeddingCandidates = null;
        // 校验配置文件中是否配置了有效的 embedding 候选模型列表
        if (aiModelProperties.getEmbedding() != null && aiModelProperties.getEmbedding().getCandidates() != null) {
            // 遍历配置中的候选模型并将其映射为前端专用的视图对象
            embeddingCandidates = aiModelProperties.getEmbedding().getCandidates().stream()
                    .map(c -> SystemSettingsVO.ModelCandidate.builder()
                            .id(c.getId()) // 复制系统唯一标识（如 snowflake-arctic-embed-1536）
                            .provider(c.getProvider()) // 复制供应商标识（如 ollama）
                            .model(c.getModel()) // 复制服务端模型名称（如 snowflake-arctic-embed:m-long）
                            .url(c.getUrl()) // 复制模型服务器地址（如 http://localhost:11434）
                            .dimension(c.getDimension() != null ? c.getDimension() : dimension) // 维度兜底
                            .priority(c.getPriority()) // 复制优先级
                            .enabled(c.getEnabled()) // 复制启用状态
                            .supportsThinking(c.getSupportsThinking()) // 复制思维链支持标志
                            .build())
                    .collect(Collectors.toList()); // 收集转换为列表
        }

        // 构造前端需要的 embedding 模型组对象
        SystemSettingsVO.ModelGroup embeddingGroup = SystemSettingsVO.ModelGroup.builder()
                .defaultModel(aiModelProperties.getEmbedding().getDefaultModel()) // 设置默认选中的模型 ID
                .candidates(embeddingCandidates != null ? embeddingCandidates : Collections.emptyList()) // 注入列表
                .build();

        // 构造 AI 设置根节点对象
        SystemSettingsVO.AISettings aiSettings = SystemSettingsVO.AISettings.builder()
                .embedding(embeddingGroup) // 将 embedding 组挂载到 AI 节点
                .build();

        // 构造 RAG 检索管线相关全局默认配置
        SystemSettingsVO.RagSettings ragSettings = SystemSettingsVO.RagSettings.builder()
                .defaultConfig(SystemSettingsVO.DefaultSettings.builder()
                        .collectionName("documind_default_store") // 默认向量集合名
                        .dimension(dimension) // 默认向量维度
                        .metricType("COSINE") // 默认采用余弦相似度
                        .build())
                .queryRewrite(SystemSettingsVO.QueryRewriteSettings.builder().enabled(true).build()) // 开启查询重写
                .memory(SystemSettingsVO.MemorySettings.builder()
                        .historyKeepTurns(8) // 默认保留 8 轮历史
                        .summaryEnabled(true) // 默认开启总结摘要
                        .summaryStartTurns(9) // 第 9 轮触发压缩
                        .summaryMaxChars(400) // 摘要最大 400 字符
                        .titleMaxLength(30) // 标题最长 30 字符
                        .build())
                .rateLimit(SystemSettingsVO.RateLimitSettings.builder()
                        .global(SystemSettingsVO.GlobalRateLimit.builder()
                                .enabled(true) // 启用限流
                                .maxConcurrent(10) // 允许 10 并发
                                .maxWaitSeconds(15) // 最长等待 15 秒
                                .leaseSeconds(30) // 锁租期 30 秒
                                .pollIntervalMs(200) // 轮询间隔 200 毫秒
                                .build())
                        .build())
                .build();

        // 构造文件上传限制规格（与后端 Servlet 配置对齐）
        SystemSettingsVO.UploadSettings uploadSettings = SystemSettingsVO.UploadSettings.builder()
                .maxFileSize(50L * 1024 * 1024)    // 限制单文件最大 50MB
                .maxRequestSize(100L * 1024 * 1024) // 限制单次请求体最大 100MB
                .build();

        // 组装最终聚合的 SystemSettingsVO 视图对象
        SystemSettingsVO vo = SystemSettingsVO.builder()
                .upload(uploadSettings) // 注入上传配置
                .rag(ragSettings) // 注入 RAG 配置
                .ai(aiSettings) // 注入 AI 配置
                .build();

        // 使用通用响应工具包装并返回成功结果
        return Results.success(vo);
    }
}
