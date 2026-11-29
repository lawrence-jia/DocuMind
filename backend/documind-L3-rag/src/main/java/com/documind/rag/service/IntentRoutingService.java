package com.documind.rag.service;

import com.documind.kb.service.KnowledgeBaseCatalog;
import com.documind.rag.core.intent.*;
import com.documind.rag.core.guidance.IntentGuidanceService;
import com.documind.rag.retrieval.RagRetrievalService.Target;
import com.documind.repository.chat.ChatRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 将迁入的 Ragent 分类/澄清接到现有任务编排；范围由本地有效库决定。 */
@Service
@RequiredArgsConstructor
public class IntentRoutingService {
    private final KnowledgeBaseCatalog catalog;
    private final IntentResolver resolver;
    private final IntentGuidanceService guidance;

    public Decision route(List<String> selected, List<String> questions, String question,
                          Function<ChatRequest,String> model, String modelId) {
        if (selected.size() > 1)
            return new Decision(null, null, selected.stream().distinct()
                    .map(id -> new Target(id, questions, 0)).toList(), "");
        var allowed = selected.isEmpty() ? catalog.listReady()
                : selected.stream().map(catalog::requireReady).toList();
        var byCollection = allowed.stream().collect(Collectors.toMap(KnowledgeBaseCatalog.Scope::collectionName, x -> x));
        var intents = resolver.resolve(questions, model, byCollection.keySet(), modelId);
        var clarify = guidance.detectAmbiguity(question, intents, model, modelId);
        if (clarify.isPrompt()) return new Decision(clarify.getPrompt(), null, List.of(), "");
        if (!intents.isEmpty() && intents.stream().allMatch(si -> resolver.isSystemOnly(si.nodeScores()))) {
            String prompt = intents.stream().flatMap(si -> si.nodeScores().stream())
                .map(ns -> ns.getNode().getPromptTemplate()).filter(Objects::nonNull).filter(x -> !x.isBlank())
                .findFirst().orElse("你是知识库助手。友好简洁地回应问候和能力咨询，不编造知识库事实或引用。");
            return new Decision(null, prompt, List.of(), "");
        }
        var queries = new LinkedHashMap<String,LinkedHashSet<String>>();
        var limits = new HashMap<String,Integer>();
        var snippets = new LinkedHashSet<String>();
        for (var sub : intents) for (var ns : NodeScoreFilters.kb(sub.nodeScores())) {
            var node = ns.getNode();
            boolean bound = false;
            for (String collection : node.getEffectiveCollectionNames()) {
                var scope = byCollection.get(collection);
                if (scope == null) continue;
                queries.computeIfAbsent(scope.id(), k -> new LinkedHashSet<>()).add(sub.subQuestion());
                limits.merge(scope.id(), node.getTopK() == null ? 0 : node.getTopK(), Math::max);
                bound = true;
            }
            if (bound) {
                if (node.getPromptSnippet() != null) snippets.add(node.getPromptSnippet());
                if (node.getPromptTemplate() != null) snippets.add(node.getPromptTemplate());
            }
        }
        // 显式选库是无意图/分类故障的回退，自动模式不能扩大到所有库。
        if (queries.isEmpty() && !selected.isEmpty()) for (String id : selected) queries.put(id, new LinkedHashSet<>(questions));
        if (queries.isEmpty()) return new Decision("没有匹配到可用的知识库意图，请补充主题或手动选择知识库。", null, List.of(), "");
        var targets = queries.entrySet().stream().limit(6)
            .map(e -> new Target(e.getKey(), List.copyOf(e.getValue()), limits.getOrDefault(e.getKey(),0))).toList();
        String instructions = String.join("\n", snippets);
        if (instructions.length() > 4096) instructions = instructions.substring(0,4096);
        return new Decision(null, null, targets, instructions);
    }
    public record Decision(String reply, String systemPrompt, List<Target> targets, String instructions) { }
}
