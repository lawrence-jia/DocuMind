package com.documind.console.trace.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.rag.trace.PageResult;
import com.documind.rag.trace.RagTraceDetailVO;
import com.documind.rag.trace.RagTraceNodeVO;
import com.documind.rag.trace.RagTraceQueryService;
import com.documind.rag.trace.RagTraceRunVO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 管理端 RAG 链路追踪查询接口。 */
@RestController
@RequestMapping("/rag/traces")
@RequiredArgsConstructor
public class RagTraceController {

    private final RagTraceQueryService traces;

    @GetMapping("/runs")
    public Result<PageResult<RagTraceRunVO>> page(@RequestParam(defaultValue = "1") int current,
                                                  @RequestParam(defaultValue = "10") int size,
                                                  @RequestParam(required = false) String traceId,
                                                  @RequestParam(required = false) String conversationId,
                                                  @RequestParam(required = false) String taskId,
                                                  @RequestParam(required = false) String status) {
        StpUtil.checkRole("admin");
        return Results.success(traces.pageRuns(current, size, traceId, conversationId, taskId, status));
    }

    @GetMapping("/runs/{traceId}")
    public Result<RagTraceDetailVO> detail(@PathVariable String traceId) {
        StpUtil.checkRole("admin");
        return Results.success(traces.detail(traceId));
    }

    @GetMapping("/runs/{traceId}/nodes")
    public Result<List<RagTraceNodeVO>> nodes(@PathVariable String traceId) {
        StpUtil.checkRole("admin");
        return Results.success(traces.nodes(traceId));
    }
}
