package com.documind.kb.controller;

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
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;

@RestController
@RequiredArgsConstructor
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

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
}
