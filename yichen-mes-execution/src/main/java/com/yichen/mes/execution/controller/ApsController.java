package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.service.ApsScheduleService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 生产排程（APS 一期）：预览 → 应用 */
@RestController
@RequestMapping("/api/v1/aps")
@RequiredArgsConstructor
public class ApsController {

    private final ApsScheduleService service;

    /** 预览：算出方案落 PREVIEW，不改工单计划日期 */
    @PostMapping("/plans")
    public Result<ApsPlanView> preview(@RequestBody ApsPlanRequest request) {
        return Result.ok(service.preview(request));
    }

    /** 应用：回写工单计划日期并取代旧方案 */
    @PostMapping("/plans/{id}/apply")
    public Result<ApsPlanView> apply(@PathVariable Long id) {
        return Result.ok(service.apply(id));
    }

    @GetMapping("/plans")
    public Result<IPage<SchedulePlan>> list(@RequestParam(defaultValue = "1") long pageNum,
                                            @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(pageNum, pageSize));
    }

    @GetMapping("/plans/{id}")
    public Result<ApsPlanView> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }
}
