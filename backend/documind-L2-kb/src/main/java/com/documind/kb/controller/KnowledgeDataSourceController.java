package com.documind.kb.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.kb.dao.entity.KnowledgeDataSourceRunDO;
import com.documind.kb.datasource.KnowledgeDataSourceService;
import com.documind.kb.datasource.KnowledgeDataSourceService.Settings;
import com.documind.kb.datasource.KnowledgeDataSourceService.Source;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/knowledge-base/{kbId}/data-sources")
@RequiredArgsConstructor
public class KnowledgeDataSourceController {
    private final KnowledgeDataSourceService sources;

    @GetMapping
    public Result<List<Source>> list(@PathVariable String kbId) {
        StpUtil.checkRole("admin");
        return Results.success(sources.list(kbId));
    }

    @PostMapping
    public Result<Source> create(@PathVariable String kbId, @Valid @RequestBody Settings settings) {
        StpUtil.checkRole("admin");
        return Results.success(sources.create(kbId, settings));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable String kbId, @PathVariable String id,
                               @Valid @RequestBody Settings settings) {
        StpUtil.checkRole("admin");
        sources.update(kbId, id, settings);
        return Results.success();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String kbId, @PathVariable String id) {
        StpUtil.checkRole("admin");
        sources.delete(kbId, id);
        return Results.success();
    }

    @PostMapping("/{id}/sync")
    public Result<KnowledgeDataSourceRunDO> sync(@PathVariable String kbId, @PathVariable String id) {
        StpUtil.checkRole("admin");
        return Results.success(sources.sync(kbId, id));
    }

    @GetMapping("/{id}/runs")
    public Result<List<KnowledgeDataSourceRunDO>> history(@PathVariable String kbId, @PathVariable String id) {
        StpUtil.checkRole("admin");
        return Results.success(sources.history(kbId, id));
    }
}
