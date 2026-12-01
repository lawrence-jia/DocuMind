package com.documind.kb.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.documind.doc.chunk.blockaware.ChunkingMode;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.documind.kb.controller.dto.KnowledgeBaseCreateDTO;
import com.documind.kb.controller.dto.KnowledgeBasePageDTO;
import com.documind.kb.controller.dto.KnowledgeBaseUpdateDTO;
import com.documind.kb.controller.vo.ChunkStrategyVO;
import com.documind.kb.controller.vo.KnowledgeBaseVO;
import com.documind.kb.service.KnowledgeBaseService;
import com.documind.kb.service.impl.KbTermBackfillService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;

@RestController
@RequiredArgsConstructor
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final KbTermBackfillService kbTermBackfillService;

    @PostMapping("/knowledge-base")
    public Result<String> createKnowledgeBase(@RequestBody KnowledgeBaseCreateDTO requestParam){
        return Results.success(knowledgeBaseService.create(requestParam));
    }

    @PutMapping("/knowledge-base/{kb-id}")
    public Result<Void> renameKnowledgeBase(@PathVariable("kb-id") String kbId,
                                            @RequestBody KnowledgeBaseUpdateDTO requestParam){
        knowledgeBaseService.rename(kbId, requestParam);
        return Results.success();
    }

    /**
     * 删除知识库
     */
    @DeleteMapping("/knowledge-base/{kb-id}")
    public Result<Void> deleteKnowledgeBase(@PathVariable("kb-id") String kbId) {
        knowledgeBaseService.delete(kbId);
        return Results.success();
    }

    /**
     * 查询知识库详情
     */
    @GetMapping("/knowledge-base/{kb-id}")
    public Result<KnowledgeBaseVO> queryKnowledgeBase(@PathVariable("kb-id") String kbId) {
        return Results.success(knowledgeBaseService.queryById(kbId));
    }

    /**
     * 分页查询知识库列表
     */
    @GetMapping("/knowledge-base")
    public Result<IPage<KnowledgeBaseVO>> pageQuery(KnowledgeBasePageDTO requestParam) {
        return Results.success(knowledgeBaseService.pageQuery(requestParam));
    }

    @GetMapping("/knowledge-base/chunk-strategies")
    public Result<List<ChunkStrategyVO>> listChunkStrategies(){
        List<ChunkStrategyVO> list = Arrays.stream(ChunkingMode.values())
                .filter(ChunkingMode::isVisible)
                .map(mode -> new ChunkStrategyVO(mode.getValue(),
                        mode.getLabel(),mode.getDefaultConfig()))
                .toList();
        return Results.success(list);

    }

    /**
     * 管理员回填存量知识库的词表向量（表一）与自动同义词映射（表二）
     */
    @PostMapping("/knowledge-base/{kb-id}/terms/backfill")
    public Result<KbTermBackfillService.BackfillResult> backfillTerms(
            @PathVariable("kb-id") String kbId) {
        StpUtil.checkRole("admin");
        return Results.success(kbTermBackfillService.backfillKnowledgeBase(kbId));
    }
}
