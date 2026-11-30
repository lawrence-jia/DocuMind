package com.documind.console.system;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.dto.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class SystemRuntimeController {
    private final SystemRuntimeService service;
    @GetMapping("/admin/system") public Result<Map<String,Object>> overview() {StpUtil.checkRole("admin");return Results.success(service.overview());}
    @GetMapping("/admin/system/health") public Result<SystemRuntimeService.Health> health() {StpUtil.checkRole("admin");return Results.success(service.health());}
    @GetMapping("/health/live") public Map<String,String> live() {return Map.of("status","UP");}
}
