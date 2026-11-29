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

package com.documind.console.audit.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.documind.console.audit.controller.request.BizChangeLogPageRequest;
import com.documind.console.audit.controller.vo.BizChangeLogVO;
import com.documind.console.audit.service.BizChangeLogService;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class BizChangeLogController {

    private final BizChangeLogService bizChangeLogService;
    private final com.documind.console.audit.service.AuditRetentionJob retention;

    @GetMapping("/biz-change-logs/export")
    public org.springframework.http.ResponseEntity<byte[]> export(BizChangeLogPageRequest request) {
        StpUtil.checkRole("admin");
        byte[] csv=bizChangeLogService.export(request);
        return org.springframework.http.ResponseEntity.ok()
            .contentType(org.springframework.http.MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .header("Cache-Control","no-store")
            .header("Content-Disposition","attachment; filename=\"audit-log-"+java.time.LocalDate.now(java.time.ZoneOffset.UTC)+".csv\"").body(csv);
    }
    @GetMapping("/biz-change-logs/policy")
    public Result<com.documind.console.audit.service.AuditRetentionJob.Policy> policy() {
        StpUtil.checkRole("admin");
        return Results.success(retention.policy());
    }

    @GetMapping("/biz-change-logs")
    public Result<IPage<BizChangeLogVO>> page(BizChangeLogPageRequest requestParam) {
        StpUtil.checkRole("admin");
        return Results.success(bizChangeLogService.page(requestParam));
    }

    @GetMapping("/biz-change-logs/{id}")
    public Result<BizChangeLogVO> get(@PathVariable String id) {
        StpUtil.checkRole("admin");
        return Results.success(bizChangeLogService.get(id));
    }
}
