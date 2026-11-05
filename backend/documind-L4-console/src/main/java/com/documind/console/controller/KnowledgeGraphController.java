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

package com.documind.console.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.console.controller.vo.GraphViewVO;
import com.documind.console.service.GraphQueryService;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.foundation.exceptions.ServiceException;
import com.documind.kb.service.KnowledgeDocumentService;
import com.documind.kb.service.KnowledgeGraphSyncService;
import com.documind.repository.graph.config.GraphProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 图谱管理浏览，复用共享 LightRAG 图谱，每个入口均要求 admin。 */
@RestController
@RequestMapping("/admin/kg")
@RequiredArgsConstructor
public class KnowledgeGraphController {

    private final GraphQueryService graphQueryService;
    private final KnowledgeGraphSyncService graphSyncService;
    private final KnowledgeDocumentService documentService;
    private final GraphProperties graphProperties;

    /** 全部参数可选；doc 优先于 collection，未限定来源时浏览全图。 */
    @GetMapping("/graph")
    public Result<GraphViewVO> graph(@RequestParam(required = false) String entity,
                                     @RequestParam(required = false) String collection,
                                     @RequestParam(required = false) String doc,
                                     @RequestParam(defaultValue = "2") int depth,
                                     @RequestParam(defaultValue = "200") int limit) {
        StpUtil.checkRole("admin");
        return Results.success(graphQueryService.getGraph(entity, collection, doc, depth, limit));
    }

    /** keyword 为空取热门标签，否则按关键字搜索。 */
    @GetMapping("/labels")
    public Result<List<String>> labels(@RequestParam(required = false) String keyword,
                                       @RequestParam(defaultValue = "50") int limit) {
        StpUtil.checkRole("admin");
        return Results.success(graphQueryService.searchEntities(keyword, limit));
    }

    /** 显式回填已有文档，仅受理 best-effort 异步请求，不表示已投递远端或构图完成。 */
    @PostMapping("/documents/{docId}/sync")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Result<Void> syncDocument(@PathVariable String docId) {
        StpUtil.checkRole("admin");
        if (!graphProperties.isLightrag()) {
            throw new ServiceException("知识图谱通道未启用（rag.graph.type=none）");
        }
        documentService.get(docId);
        graphSyncService.syncDocument(docId);
        return Results.success().setMessage("已受理图谱同步请求，将尽力异步投递；不代表远端处理完成");
    }
}
