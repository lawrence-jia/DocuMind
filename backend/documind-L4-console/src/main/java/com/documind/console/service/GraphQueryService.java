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

package com.documind.console.service;

import com.documind.console.controller.vo.GraphViewVO;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.repository.graph.GraphFileSource;
import com.documind.repository.graph.LightRagClient;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 直接复用 LightRAG 单实例的可视化查询服务，不连接 Neo4j、不建立本地状态表或轮询任务。
 * 管理路由始终存在；未启用、远端错误或无效响应均以业务异常明确提示。
 */
@Service
@RequiredArgsConstructor
public class GraphQueryService {

    private final ObjectProvider<LightRagClient> lightRagClientProvider;

    /**
     * entity 为空取全图；doc 全局唯一且优先于 collection。
     * depth 非正默认 2；limit 非正默认 200，最大 1000。
     * 限定来源时先拉宽至服务端 1000 节点，再做精确来源过滤与展示截断。
     */
    public GraphViewVO getGraph(String entity, String collection, String doc, int depth, int limit) {
        LightRagClient client = requireClient();
        int maxDepth = depth > 0 ? depth : 2;
        int maxNodes = limit > 0 ? Math.min(limit, 1000) : 200;
        String label = !isBlank(entity) ? entity : "*";
        boolean scoped = !isBlank(doc) || !isBlank(collection);
        int fetchNodes = scoped ? 1000 : maxNodes;
        return mapGraph(client.fetchGraph(label, maxDepth, fetchNodes), collection, doc, maxNodes);
    }

    /** keyword 为空取热门标签；limit 的端点上限由客户端按热门 / 搜索分别收敛。 */
    public List<String> searchEntities(String keyword, int limit) {
        return requireClient().fetchLabels(keyword, limit);
    }

    private LightRagClient requireClient() {
        LightRagClient client = lightRagClientProvider.getIfAvailable();
        if (client == null) {
            throw new ServiceException("知识图谱通道未启用（rag.graph.type=none）");
        }
        return client;
    }

    /**
     * 节点名取 entity_id、labels[0]、内部 id；关系名取 keywords、type。
     * 仅凭端点都存在不能证明边归属：节点和边分别验证 file_path 的独立来源 token，
     * 再去除过滤或截断造成的悬空边。保留 LightRAG 的原始相关性顺序和截断标记。
     */
    private GraphViewVO mapGraph(JsonNode root, String collection, String doc, int limit) {
        if (root == null || !root.path("nodes").isArray() || !root.path("edges").isArray()
                || !root.path("is_truncated").isBoolean()) {
            throw new ServiceException("LightRAG 图谱响应格式不受支持");
        }
        List<GraphViewVO.Node> nodes = new ArrayList<>();
        List<GraphViewVO.Edge> edges = new ArrayList<>();
        boolean truncated = root.path("is_truncated").asBoolean(false);
        Set<String> keptIds = new HashSet<>();
        for (JsonNode node : root.path("nodes")) {
            String id = node.path("id").asText("");
            if (isBlank(id)) {
                throw new ServiceException("LightRAG 图谱节点缺少 ID");
            }
            JsonNode props = node.path("properties");
            if (!matchesSource(props.path("file_path"), collection, doc)) {
                continue;
            }
            if (nodes.size() >= limit) {
                truncated = true;
                break;
            }
            String name = props.path("entity_id").asText("");
            if (isBlank(name)) {
                JsonNode labels = node.path("labels");
                if (labels.isArray() && !labels.isEmpty()) {
                    name = labels.get(0).asText("");
                }
            }
            keptIds.add(id);
            nodes.add(GraphViewVO.Node.builder()
                    .id(id)
                    .name(!isBlank(name) ? name : id)
                    .type(props.path("entity_type").asText(""))
                    .description(cleanMerged(props.path("description").asText(""), "\n"))
                    .build());
        }
        for (JsonNode edge : root.path("edges")) {
            String source = edge.path("source").asText("");
            String target = edge.path("target").asText("");
            if (isBlank(source) || isBlank(target) || !keptIds.contains(source) || !keptIds.contains(target)) {
                continue;
            }
            JsonNode props = edge.path("properties");
            if (!matchesSource(props.path("file_path"), collection, doc)) {
                continue;
            }
            String label = cleanMerged(props.path("keywords").asText(""), " / ");
            if (isBlank(label)) {
                label = edge.path("type").asText("");
            }
            String id = edge.path("id").asText("");
            edges.add(GraphViewVO.Edge.builder()
                    .id(!isBlank(id) ? id : source + "-" + target)
                    .source(source)
                    .target(target)
                    .label(label)
                    .description(cleanMerged(props.path("description").asText(""), "\n"))
                    .build());
        }
        return GraphViewVO.builder().nodes(nodes).edges(edges).truncated(truncated).build();
    }

    /**
     * LightRAG 用 <SEP> 合并跨文档来源；先切 token 再解析全名，禁止 contains(doc/collection)。
     * 兼容来源数组；缺少或无法解析来源时不归入任何限定范围。
     */
    private boolean matchesSource(JsonNode filePaths, String collection, String doc) {
        if (isBlank(doc) && isBlank(collection)) {
            return true;
        }
        if (filePaths.isArray()) {
            for (JsonNode path : filePaths) {
                if (matchesSource(path, collection, doc)) {
                    return true;
                }
            }
            return false;
        }
        for (String token : filePaths.asText("").split("<SEP>")) {
            GraphFileSource source = GraphFileSource.parse(token.trim());
            if (source != null && (!isBlank(doc) ? doc.equals(source.docId())
                    : collection.equals(source.collectionName()))) {
                return true;
            }
        }
        return false;
    }

    /** 归一多来源合并的描述与关键词：逐段去空白、去重并使用展示连接符重组。 */
    private static String cleanMerged(String raw, String joiner) {
        if (isBlank(raw)) {
            return "";
        }
        List<String> seen = new ArrayList<>();
        for (String part : raw.split("<SEP>")) {
            String piece = part.trim();
            if (!isBlank(piece) && !seen.contains(piece)) {
                seen.add(piece);
            }
        }
        return String.join(joiner, seen);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
