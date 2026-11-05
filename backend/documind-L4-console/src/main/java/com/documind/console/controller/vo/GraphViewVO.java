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

package com.documind.console.controller.vo;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/** LightRAG 管理视图；仅暴露节点、边与截断标记，不包含 file_path、连接配置或凭据。 */
@Data
@Builder
public class GraphViewVO {
    private List<Node> nodes;
    private List<Edge> edges;
    private boolean truncated;

    @Data
    @Builder
    public static class Node {
        private String id;
        private String name;
        private String type;
        private String description;
    }

    @Data
    @Builder
    public static class Edge {
        private String id;
        private String source;
        private String target;
        private String label;
        private String description;
    }
}
