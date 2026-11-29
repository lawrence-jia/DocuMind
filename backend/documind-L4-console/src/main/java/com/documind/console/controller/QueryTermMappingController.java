package com.documind.console.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.console.service.QueryTermMappingService;
import com.documind.console.service.QueryTermMappingService.Page;
import com.documind.console.service.QueryTermMappingService.Payload;
import com.documind.foundation.constants.BizChangeLogContext;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.mzt.logapi.starter.annotation.LogRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/mappings")
@RequiredArgsConstructor
public class QueryTermMappingController {
    private final QueryTermMappingService mappings;

    @GetMapping
    public Result<Page> page(@RequestParam(defaultValue = "1") int current,
                             @RequestParam(defaultValue = "10") int size,
                             @RequestParam(required = false) String keyword) {
        StpUtil.checkRole("admin");
        return Results.success(mappings.page(current, size, keyword));
    }

    @PostMapping
    @LogRecord(type="QUERY_TERM_MAPPING", subType="CREATE", bizNo="{{#bizChangeBizId}}", success="创建术语映射", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public Result<String> create(@RequestBody Payload payload) {
        StpUtil.checkRole("admin");
        return Results.success(mappings.create(payload));
    }

    @PutMapping("/{id}")
    @LogRecord(type="QUERY_TERM_MAPPING", subType="UPDATE", bizNo="{{#id}}", success="修改术语映射", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public Result<Void> update(@PathVariable String id, @RequestBody Payload payload) {
        StpUtil.checkRole("admin");
        mappings.update(id, payload);
        return Results.success();
    }

    @DeleteMapping("/{id}")
    @LogRecord(type="QUERY_TERM_MAPPING", subType="DELETE", bizNo="{{#id}}", success="删除术语映射", fail="业务操作失败", extra=BizChangeLogContext.SNAPSHOT_EXPRESSION)
    public Result<Void> delete(@PathVariable String id) {
        StpUtil.checkRole("admin");
        mappings.delete(id);
        return Results.success();
    }
}
