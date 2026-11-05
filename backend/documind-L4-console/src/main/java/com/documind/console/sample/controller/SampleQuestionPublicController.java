package com.documind.console.sample.controller;
import com.documind.console.sample.service.SampleQuestionService;
import com.documind.console.sample.controller.vo.SampleQuestionVO;
import com.documind.foundation.dto.*;
import com.documind.foundation.context.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController
@RequiredArgsConstructor
public class SampleQuestionPublicController {
    private final SampleQuestionService service;
    @GetMapping("/rag/sample-questions")
    public Result<List<SampleQuestionVO>> list(@RequestParam(defaultValue="3") int limit) {
        UserContext.requireUser();
        return Results.success(service.listRandomQuestions(limit));
    }
}
