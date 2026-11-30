/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.documind.rag.core.guidance;

import cn.hutool.core.util.StrUtil;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.documind.rag.core.intent.IntentNode;
import com.documind.rag.core.intent.NodeScore;
import com.documind.rag.core.prompt.PromptTemplateLoader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.documind.rag.constant.RAGConstant.GUIDANCE_AMBIGUITY_CHECK_PROMPT_PATH;

/**
 * LLM 歧义确认器
 * 规则层只能发现候选路径重名，是否真的要用户二选一由 LLM 判断
 * 纯 RAG 是只读流程，判不出来时一律放行联合检索，不能因为模型异常反复阻断用户
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AmbiguityLLMChecker {


    private final PromptTemplateLoader promptTemplateLoader;

    /**
     * 调用 LLM 确认是否存在歧义，响应非法或调用失败时返回 false
     */
    public boolean checkAmbiguity(String question, List<NodeScore> ranked, java.util.function.Function<com.documind.repository.chat.ChatRequest,String> model, String modelId) {
        String candidatesText = buildCandidatesText(ranked);
        String prompt = promptTemplateLoader.render(
                GUIDANCE_AMBIGUITY_CHECK_PROMPT_PATH,
                Map.of(
                        "question", question,
                        "candidates", candidatesText
                )
        );

        var request = new com.documind.repository.chat.ChatRequest(modelId, List.of(new com.documind.repository.chat.ChatMessage(com.documind.repository.chat.ChatMessage.Role.USER,prompt)), 512);

        try {
            String raw = model.apply(request);
            String cleaned = raw.strip().replaceFirst("(?s)^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
            JsonElement root = JsonParser.parseString(cleaned);

            if (!root.isJsonObject()) {
                log.warn("歧义确认 LLM 返回非 JSON 对象, 降级为跳过澄清: {}", "[omitted]");
                return false;
            }

            JsonObject obj = root.getAsJsonObject();
            if (obj.has("ambiguous")) {
                boolean ambiguous = obj.get("ambiguous").getAsBoolean();
                String reason = obj.has("reason") ? obj.get("reason").getAsString() : "";

                return ambiguous;
            }

            log.warn("歧义确认 LLM 返回缺少 ambiguous 字段, 降级为跳过澄清: {}", "[omitted]");
            return false;
        } catch (java.util.concurrent.CancellationException e) { throw e;
        } catch (Exception e) {
            log.warn("歧义确认调用失败，跳过澄清 ({})", e.getClass().getSimpleName());
            return false;
        }
    }

    private String buildCandidatesText(List<NodeScore> ranked) {
        return ranked.stream()
                .map(ns -> {
                    IntentNode node = ns.getNode();
                    String fullPath = StrUtil.blankToDefault(node.getFullPath(), StrUtil.emptyIfNull(node.getName()));
                    StringBuilder line = new StringBuilder(String.format("- 意图ID: %s, 名称: %s, 完整路径: %s",
                            node.getId(), node.getName(), fullPath));
                    if (StrUtil.isNotBlank(node.getDescription())) {
                        line.append(", 说明: ").append(node.getDescription());
                    }
                    return line.append(String.format(", 匹配分数: %.2f", ns.getScore())).toString();
                })
                .collect(Collectors.joining("\n"));
    }
}
