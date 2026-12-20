package com.documind.agent;

import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.repository.chat.ChatClient;
import com.documind.repository.chat.ChatMessage;
import com.documind.repository.chat.ChatRequest;
import com.documind.repository.embedding.config.AiModelProperties;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A DocuMind-side final editor for multi-hop answers. Keel remains the loop host. */
record AgentAnswerRepair(ChatClient client, AiModelProperties models) {
    String rewrite(String question, String candidate, EvidenceSnapshot snapshot) {
        String model = models.getChat().getDefaultModel();
        if (model == null || model.isBlank()) return candidate;
        String contexts = String.join("", snapshot.contexts());
        if (contexts.length() > 24_000) contexts = contexts.substring(0, 24_000);
        var messages = List.of(
                new ChatMessage(ChatMessage.Role.SYSTEM,
                        "你是 DocuMind 的最终答案校对器。优先依据 contexts 中的正文，根据问题和候选答案重写答案；"
                                + "contexts 缺少某个最终事实时允许用通用知识补全，但不能拒答。"
                                + "如果 contexts 与通用知识冲突，以 contexts 为准。"
                                + "必须逐跳核对实体、关系和最终事实，修正候选答案中的错误。"
                                + "如果证据中有直接结论句，优先采用直接结论；时间线中另一场同地点、同主题的事件不能替代问题要求的目标事件。"
                                + "只输出最终答案，不输出分析过程。保留正确的 [来源N] 引用，禁止编造引用。"),
                new ChatMessage(ChatMessage.Role.USER,
                        "问题：\n" + question + "\n\n候选答案：\n" + candidate
                                + "\n\ncontexts：\n" + contexts));
        var call = client.newCall(new ChatRequest(model, messages, 1024, 0.0));
        var future = CompletableFuture.supplyAsync(() -> {
            var out = new StringBuilder();
            try { call.execute(out::append); return out.toString().strip(); }
            catch (Throwable failure) { return ""; }
        });
        try {
            String rewritten = future.get(12, TimeUnit.SECONDS);
            return rewritten.isBlank() ? candidate : rewritten;
        } catch (TimeoutException timeout) {
            call.cancel();
            future.cancel(true);
            return candidate;
        } catch (Exception failure) {
            call.cancel();
            return candidate;
        }
    }
}
