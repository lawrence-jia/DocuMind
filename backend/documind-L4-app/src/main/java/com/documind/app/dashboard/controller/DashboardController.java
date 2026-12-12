package com.documind.app.dashboard.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.documind.app.dashboard.service.DashboardService;
import com.documind.foundation.dto.Result;
import com.documind.foundation.dto.Results;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin/dashboard")
@RequiredArgsConstructor
public class DashboardController {
    private final DashboardService dashboard;

    @GetMapping("/overview")
    public Result<DashboardService.Overview> overview(@RequestParam(defaultValue = "24h") String window) {
        StpUtil.checkRole("admin");
        return Results.success(dashboard.overview(window));
    }

    @GetMapping("/performance")
    public Result<DashboardService.Performance> performance(@RequestParam(defaultValue = "24h") String window) {
        StpUtil.checkRole("admin");
        return Results.success(dashboard.performance(window));
    }

    @GetMapping("/feedback")
    public Result<DashboardService.Feedback> feedback(@RequestParam(defaultValue = "1") int current,
            @RequestParam(defaultValue = "20") int size) {
        StpUtil.checkRole("admin");
        return Results.success(dashboard.feedback(current, size));
    }

    @GetMapping("/trends")
    public Result<DashboardService.Trends> trends(@RequestParam String metric,
                                                  @RequestParam(defaultValue = "7d") String window,
                                                  @RequestParam(defaultValue = "day") String granularity) {
        StpUtil.checkRole("admin");
        return Results.success(dashboard.trends(metric, window, granularity));
    }
}
