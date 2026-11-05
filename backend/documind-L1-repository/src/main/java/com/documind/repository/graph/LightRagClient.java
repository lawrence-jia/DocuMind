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

package com.documind.repository.graph;

import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.graph.config.GraphProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * LightRAG 单实例 HTTP 客户端。一次检索即全图，按 file_path 解析知识库 / 文档归属，
 * 不向 /query 虚构 per-request workspace。
 * 检索及文档写删沿用参考的 best-effort；管理读取严格报错，不将服务失败伪装为空图。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "rag.graph", name = "type", havingValue = "lightrag")
public class LightRagClient {

    private static final MediaType JSON = MediaType.parse("application/json");

    /** 不依赖外部命名 Bean，也不继承流式客户端的无限 read/call timeout。 */
    private final OkHttpClient httpClient = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(5))
            .readTimeout(Duration.ofSeconds(30))
            .writeTimeout(Duration.ofSeconds(30))
            .callTimeout(Duration.ofSeconds(45))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build();
    private final ObjectMapper objectMapper;
    private final GraphProperties properties;

    public LightRagClient(ObjectMapper objectMapper, GraphProperties properties) {
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    /**
     * only_need_context=true 仅取证据，不让 LightRAG 生成答案。
     * collections 为空时全部归入 matched，否则按精确库名切分；两份保持全图统一排名。
     */
    public GraphEvidence retrieveByScope(String question, String mode, int topK, Collection<String> collections) {
        if (isBlank(question)) {
            return GraphEvidence.empty();
        }
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("query", question);
            String defaultMode = properties.getLightrag().getQueryMode();
            body.put("mode", !isBlank(mode) ? mode : (!isBlank(defaultMode) ? defaultMode : "hybrid"));
            body.put("only_need_context", true);
            body.put("include_references", true);
            body.put("include_chunk_content", true);
            if (topK > 0) {
                body.put("top_k", topK);
            }
            return parseReferences(postQuery(body), collections);
        } catch (Exception failure) {
            // 不输出异常 message、响应体、请求头或完整 URL，防止服务端 key 被间接透出。
            log.warn("LightRAG 检索失败，降级为空结果 ({})", failure.getClass().getSimpleName());
            return GraphEvidence.empty();
        }
    }

    /** 拉取子图，label 为空视为 *；非 2xx、空响应或无效图结构抛 ServiceException。 */
    public JsonNode fetchGraph(String label, int maxDepth, int maxNodes) {
        try {
            HttpUrl target = endpoint("/graphs").newBuilder()
                    .addQueryParameter("label", !isBlank(label) ? label : "*")
                    .addQueryParameter("max_depth", String.valueOf(Math.max(1, maxDepth)))
                    .addQueryParameter("max_nodes", String.valueOf(clamp(maxNodes, 200, 1000)))
                    .build();
            JsonNode root = execute(auth(new Request.Builder().url(target).get()), httpClient);
            if (!root.isObject() || !root.path("nodes").isArray() || !root.path("edges").isArray()
                    || !root.path("is_truncated").isBoolean()) {
                throw new ServiceException("LightRAG 图谱响应格式不受支持");
            }
            return root;
        } catch (ServiceException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new ServiceException("LightRAG 图谱拉取失败，请检查服务与配置");
        }
    }

    /** keyword 为空取热门标签，否则模糊搜索；管理错误不降级为空列表。 */
    public List<String> fetchLabels(String keyword, int limit) {
        try {
            boolean popular = isBlank(keyword);
            HttpUrl.Builder target = endpoint(popular ? "/graph/label/popular" : "/graph/label/search").newBuilder();
            if (popular) {
                target.addQueryParameter("limit", String.valueOf(clamp(limit, 300, 1000)));
            } else {
                target.addQueryParameter("q", keyword)
                        .addQueryParameter("limit", String.valueOf(clamp(limit, 50, 100)));
            }
            JsonNode root = execute(auth(new Request.Builder().url(target.build()).get()), httpClient);
            if (!root.isArray()) {
                throw new ServiceException("LightRAG 标签响应格式不受支持");
            }
            List<String> labels = new ArrayList<>();
            for (JsonNode node : root) {
                String value = node.isTextual() ? node.asText("")
                        : node.path("label").asText(node.path("name").asText(""));
                if (isBlank(value)) {
                    throw new ServiceException("LightRAG 标签响应格式不受支持");
                }
                labels.add(value);
            }
            return labels;
        } catch (ServiceException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new ServiceException("LightRAG 标签检索失败，请检查服务与配置");
        }
    }

    /** 写入文档全文，fileSource 应使用 GraphFileSource.encode(collectionName, docId)。 */
    public void insertText(String text, String fileSource) {
        if (isBlank(text)) {
            return;
        }
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("text", text);
            if (!isBlank(fileSource)) {
                body.put("file_source", fileSource);
            }
            post("/documents/text", body);
        } catch (Exception failure) {
            log.warn("LightRAG 文档写入失败 ({})", failure.getClass().getSimpleName());
        }
    }

    /** docId 雪花全局唯一；解析后全值相等，绝不按子串匹配。 */
    public void deleteByDoc(String docId) {
        if (isBlank(docId)) {
            return;
        }
        deleteMatching(filePath -> {
            GraphFileSource source = GraphFileSource.parse(filePath);
            return source != null && docId.equals(source.docId());
        });
    }

    /** 精确库名删除，kb 与 kb_hr 等互为前缀的库不会相互影响。 */
    public void deleteByCollection(String collectionName) {
        if (isBlank(collectionName)) {
            return;
        }
        deleteMatching(filePath -> {
            GraphFileSource source = GraphFileSource.parse(filePath);
            return source != null && collectionName.equals(source.collectionName());
        });
    }

    /** LightRAG 删除使用其内容派生内部 doc_id，先列举再按精确来源匹配后批量删除。 */
    private void deleteMatching(Predicate<String> filePathMatch) {
        try {
            JsonNode statuses = get("/documents").path("statuses");
            if (!statuses.isObject()) {
                throw new ServiceException("LightRAG 文档列表响应格式不受支持");
            }
            Set<String> docIds = new LinkedHashSet<>();
            for (JsonNode group : statuses) {
                if (!group.isArray()) {
                    throw new ServiceException("LightRAG 文档列表响应格式不受支持");
                }
                for (JsonNode document : group) {
                    String filePath = document.path("file_path").asText("");
                    if (!isBlank(filePath) && filePathMatch.test(filePath)) {
                        String id = document.path("id").asText("");
                        if (!isBlank(id)) {
                            docIds.add(id);
                        }
                    }
                }
            }
            if (!docIds.isEmpty()) {
                ObjectNode body = objectMapper.createObjectNode();
                body.set("doc_ids", objectMapper.valueToTree(docIds));
                delete("/documents/delete_document", body);
            }
        } catch (Exception failure) {
            log.warn("LightRAG 文档删除失败 ({})", failure.getClass().getSimpleName());
        }
    }

    /** HTTP 层使用检索预算，非正配置回退 15 秒，不能退化为无限等待。 */
    private JsonNode postQuery(JsonNode body) throws Exception {
        long timeoutMs = properties.getRetrievalTimeoutMs() > 0 ? properties.getRetrievalTimeoutMs() : 15000;
        OkHttpClient queryClient = httpClient.newBuilder()
                .callTimeout(Duration.ofMillis(timeoutMs))
                .readTimeout(Duration.ofMillis(timeoutMs))
                .writeTimeout(Duration.ofMillis(timeoutMs))
                .connectTimeout(Duration.ofMillis(Math.min(5000, timeoutMs)))
                .build();
        return execute(auth(new Request.Builder().url(endpoint("/query"))
                .post(RequestBody.create(objectMapper.writeValueAsString(body), JSON))), queryClient);
    }

    private JsonNode post(String path, JsonNode body) throws Exception {
        return execute(auth(new Request.Builder().url(endpoint(path))
                .post(RequestBody.create(objectMapper.writeValueAsString(body), JSON))), httpClient);
    }

    private JsonNode get(String path) throws Exception {
        return execute(auth(new Request.Builder().url(endpoint(path)).get()), httpClient);
    }

    private JsonNode delete(String path, JsonNode body) throws Exception {
        return execute(auth(new Request.Builder().url(endpoint(path))
                .delete(RequestBody.create(objectMapper.writeValueAsString(body), JSON))), httpClient);
    }

    private HttpUrl endpoint(String path) {
        String configured = properties.getLightrag().getBaseUrl();
        HttpUrl base = !isBlank(configured) ? HttpUrl.parse(configured.strip()) : null;
        if (base == null || !base.username().isEmpty() || !base.password().isEmpty()
                || base.query() != null || base.fragment() != null) {
            throw new ServiceException("LightRAG 服务地址配置无效");
        }
        HttpUrl result = HttpUrl.parse(base.toString().replaceAll("/+$", "") + path);
        if (result == null) {
            throw new ServiceException("LightRAG 服务地址配置无效");
        }
        return result;
    }

    /** 本地无 key 默认不发送此头；不跟随重定向，避免把 key 转发到其他地址。 */
    private Request.Builder auth(Request.Builder builder) {
        String apiKey = properties.getLightrag().getApiKey();
        if (!isBlank(apiKey)) {
            builder.header("X-API-Key", apiKey);
        }
        return builder.header("Accept", "application/json");
    }

    /** 严格执行，错误消息只含本地常量和 HTTP 状态码，不透传服务端响应 / 凭据。 */
    private JsonNode execute(Request.Builder builder, OkHttpClient client) throws Exception {
        try (Response response = client.newCall(builder.build()).execute()) {
            if (!response.isSuccessful()) {
                throw new ServiceException("LightRAG 请求失败，HTTP " + response.code());
            }
            String body = response.body() != null ? response.body().string() : "";
            if (isBlank(body)) {
                throw new ServiceException("LightRAG 返回空或无效 JSON 响应");
            }
            JsonNode root;
            try {
                root = objectMapper.readTree(body);
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new ServiceException("LightRAG 返回空或无效 JSON 响应");
            }
            if (root == null || root.isNull()) {
                throw new ServiceException("LightRAG 返回空或无效 JSON 响应");
            }
            return root;
        }
    }

    /**
     * references 为文档级证据，不伪造本地 chunkId。分数为全图名次的 1/(rank+1)，
     * matched/unmatched 不分别重排；无正文 reference 跳过，file_path 不得冒充知识正文。
     * 无 references 的 response 仅在未限定库时兜底，限定库时无法归属故丢弃。
     */
    private GraphEvidence parseReferences(JsonNode root, Collection<String> collections) {
        boolean filterByCollection = collections != null && !collections.isEmpty();
        List<GraphEvidence.Chunk> matched = new ArrayList<>();
        List<GraphEvidence.Chunk> unmatched = new ArrayList<>();
        JsonNode references = root.path("references");
        if (references.isArray() && !references.isEmpty()) {
            int rank = 0;
            for (JsonNode ref : references) {
                int globalRank = rank++;
                String refId = ref.path("reference_id").asText("");
                String filePath = ref.path("file_path").asText("");
                StringBuilder text = new StringBuilder();
                JsonNode content = ref.path("content");
                if (content.isArray()) {
                    for (JsonNode part : content) {
                        String value = part.asText("");
                        if (!isBlank(value)) {
                            text.append(value).append('\n');
                        }
                    }
                } else if (content.isTextual()) {
                    text.append(content.asText());
                }
                String body = text.toString().trim();
                if (isBlank(body)) {
                    continue;
                }
                GraphFileSource source = GraphFileSource.parse(filePath);
                boolean inScope = !filterByCollection || (source != null && collections.contains(source.collectionName()));
                String docId = source != null ? source.docId() : null;
                (inScope ? matched : unmatched).add(new GraphEvidence.Chunk(
                        !isBlank(refId) ? refId : "graph:" + globalRank,
                        body,
                        1.0 / (globalRank + 1),
                        source != null ? source.collectionName() : null,
                        docId,
                        docId != null ? null : (!isBlank(filePath) ? filePath : null)));
            }
            return new GraphEvidence(matched, unmatched);
        }
        String context = root.path("response").asText("");
        if (!isBlank(context)) {
            if (filterByCollection) {
                log.warn("LightRAG 未返回 references，兜底上下文无法按库归属已丢弃，请检查服务端版本");
            } else {
                matched.add(new GraphEvidence.Chunk("graph:context", context, 1.0, null, null, null));
            }
        }
        return new GraphEvidence(matched, unmatched);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static int clamp(int value, int fallback, int max) {
        return Math.min(value > 0 ? value : fallback, max);
    }
}
