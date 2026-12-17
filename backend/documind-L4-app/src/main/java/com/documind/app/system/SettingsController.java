package com.documind.app.system;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;

@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/system/settings")
public class SettingsController {
    private final RuntimeSettings settings;

    public record Version(String revision) {}
    public record Update(String revision, Map<String, JsonNode> changes) {
        @Override public String toString() { return "Update[redacted]"; }
    }

    @GetMapping
    public Result<RuntimeSettings.View> view() {
        StpUtil.checkRole("admin");
        return Results.success(settings.view());
    }

    @PutMapping
    public Result<RuntimeSettings.View> save(@RequestBody Update request) throws IOException {
        StpUtil.checkRole("admin");
        var result = settings.save(request.revision(), request.changes());
        log.info("Admin {} saved settings {} fields {}", StpUtil.getLoginId(), result.revision(), request.changes().keySet());
        return Results.success(result);
    }

    @PostMapping("/discard")
    public Result<RuntimeSettings.View> discard(@RequestBody Version request) throws IOException {
        StpUtil.checkRole("admin");
        var result = settings.discard(request.revision());
        log.info("Admin {} discarded settings {}", StpUtil.getLoginId(), request.revision());
        return Results.success(result);
    }

    @PostMapping("/apply")
    public Result<RuntimeSettings.View> apply(@RequestBody Version request) throws IOException {
        StpUtil.checkRole("admin");
        var result = settings.apply(request.revision());
        log.info("Admin {} requested settings activation {}", StpUtil.getLoginId(), request.revision());
        return Results.success(result);
    }
}
