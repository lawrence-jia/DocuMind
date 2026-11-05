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

import java.util.List;

/**
 * 全图证据按目标知识库切分；两份各自有序，分数均取自全图统一排名。
 * collections 为空时证据全部进入 matched，不把图谱 reference ID 冒充本地 chunkId。
 */
public record GraphEvidence(List<Chunk> matched, List<Chunk> unmatched) {

    public static GraphEvidence empty() {
        return new GraphEvidence(List.of(), List.of());
    }

    /**
     * 文档级图谱证据。id 是 LightRAG reference ID 或 graph: 前缀兜底 ID，非本地分块 ID；
     * docId 可用于按真实文档补标题，无法解析来源时 collectionName/docId 为空。
     */
    public record Chunk(String id, String text, double score, String collectionName, String docId, String docName) {
    }
}
