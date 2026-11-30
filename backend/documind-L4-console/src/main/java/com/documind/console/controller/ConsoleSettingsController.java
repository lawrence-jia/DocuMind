package com.documind.console.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.console.controller.vo.SystemSettingsVO;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.rag.config.RagChatProperties;
import com.documind.repository.embedding.config.AiModelProperties;
import com.documind.repository.vector.config.RagVectorProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

@RestController
@RequiredArgsConstructor
public class ConsoleSettingsController {
    private final AiModelProperties models;
    private final RagVectorProperties vectors;
    private final RagChatProperties chat;
    private final MultipartProperties multipart;

    @GetMapping("/rag/settings")
    public Result<SystemSettingsVO> getSettings() {
        StpUtil.checkRole("admin");

        var upload = new SystemSettingsVO.Upload(multipart.getMaxFileSize().toBytes(), multipart.getMaxRequestSize().toBytes());
        var rag = new SystemSettingsVO.Rag(
                new SystemSettingsVO.VectorDefaults(vectors.getDimension()),
                new SystemSettingsVO.Retrieval(chat.getTopK(), chat.getMaxDistance(), chat.getMaxContextChars(),
                        chat.getMaxInputBytes(), chat.getMaxOutputTokens()),
                new SystemSettingsVO.QueryRewrite(chat.isQueryRewriteEnabled(), chat.getMaxSearchQuestions()),
                new SystemSettingsVO.Memory(chat.getHistoryKeepTurns(), chat.getMaxHistoryChars(), chat.isSummaryEnabled(),
                        chat.getSummaryStartTurns(), chat.getMaxSummaryChars()),
                new SystemSettingsVO.Execution(chat.getMaxConcurrentTasks(), chat.getMaxQueuedTasks(),
                        chat.getTaskTimeoutSeconds(), chat.getMaxAnswerChars()));
        var chatCandidates = models.getChat().getCandidates().stream()
                .map(c -> new SystemSettingsVO.ChatCandidate(c.getId(), c.getProtocol(), c.getModel(), origin(c.getUrl()),
                        Boolean.TRUE.equals(c.getEnabled()), StringUtils.hasText(c.getApiKey())))
                .toList();
        var embeddingCandidates = models.getEmbedding().getCandidates().stream()
                .map(c -> new SystemSettingsVO.EmbeddingCandidate(c.getId(), c.getProvider(), c.getModel(), origin(c.getUrl()),
                        c.getDimension(), c.getPriority(), Boolean.TRUE.equals(c.getEnabled())))
                .toList();
        var ai = new SystemSettingsVO.AI(
                new SystemSettingsVO.ChatGroup(models.getChat().getDefaultModel(), chatCandidates),
                new SystemSettingsVO.EmbeddingGroup(models.getEmbedding().getDefaultModel(), embeddingCandidates));
        return Results.success(new SystemSettingsVO(upload, rag, ai));
    }

    private String origin(String value) {
        if (!StringUtils.hasText(value)) return null;
        try {
            URI uri = new URI(value.strip());
            String scheme = uri.getScheme();
            if (scheme == null || uri.getHost() == null || uri.getPort() > 65535) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            return new URI(scheme, null, uri.getHost(), uri.getPort(), null, null, null).toASCIIString();
        } catch (IllegalArgumentException | URISyntaxException invalid) {
            return null;
        }
    }
}
