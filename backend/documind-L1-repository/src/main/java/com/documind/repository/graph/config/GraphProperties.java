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

package com.documind.repository.graph.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 图谱连接与检索配置。type=none 时不注册 LightRagClient，管理路由仍可明确提示未启用。
 * 单实例即单图，知识库和文档归属由 GraphFileSource 在结果侧精确判定。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.graph")
public class GraphProperties {

    private String type = "none";
    private LightRag lightrag = new LightRag();

    /** 图谱侧 embedding 标识，独立于知识库向量 embedding，首次索引后不可随意更换。 */
    private String embeddingModel = "";

    /** 由 RAG 图谱检索通道读取，不影响管理浏览及文档同步。 */
    private boolean retrievalEnabled = false;
    private int retrievalTopK = 20;
    private long retrievalTimeoutMs = 15000;

    public boolean isLightrag() {
        return "lightrag".equalsIgnoreCase(type);
    }

    @Data
    public static class LightRag {
        private String baseUrl = "http://127.0.0.1:9621";

        /** 仅服务端向 LightRAG 发送 X-API-Key，不进入管理 DTO 或配置日志。 */
        @ToString.Exclude
        private String apiKey = "";

        /** naive / local / global / hybrid / mix；默认 hybrid，避免混入内部向量召回。 */
        private String queryMode = "hybrid";
    }
}
