package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.ApsLoadView;
import com.yichen.mes.execution.dto.ApsPlanRequest;
import com.yichen.mes.execution.dto.ApsPlanView;
import com.yichen.mes.execution.entity.SchedulePlan;
import com.yichen.mes.execution.service.ApsLoadService;
import com.yichen.mes.execution.service.ApsScheduleService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/** 生产排程（APS 一期）：预览 → 应用 */
@RestController
@RequestMapping("/api/v1/aps")
@RequiredArgsConstructor
public class ApsController {

    private final ApsScheduleService service;
    private final ApsLoadService loadService;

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

    /** 产能负荷图：区间内每台可用工位每天「已排 / 可用」，与排程占用同源 */
    @GetMapping("/load")
    public Result<ApsLoadView> load(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long stationId) {
        return Result.ok(loadService.load(from, to, stationId));
    }
}
