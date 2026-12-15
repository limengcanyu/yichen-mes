package com.yichen.mes.report.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.report.dto.DashboardOverview;
import com.yichen.mes.report.dto.OeeResult;
import com.yichen.mes.report.dto.SpcChart;
import com.yichen.mes.report.dto.TrendPoint;
import com.yichen.mes.report.service.ReportService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 报表接口，路径 /api/v1/report（车间看板 / OEE / SPC，只读） */
@RestController
@RequestMapping("/api/v1/report")
@RequiredArgsConstructor
public class ReportController {

    private final ReportService reportService;

    /** 看板总览：产量、良率、在制、计划达成率、检验合格率、未关 NCR */
    @GetMapping("/overview")
    public Result<DashboardOverview> overview(@RequestParam(defaultValue = "7") int days) {
        return Result.ok(reportService.overview(days));
    }

    /** 产量趋势（按自然日，缺失补零） */
    @GetMapping("/output-trend")
    public Result<List<TrendPoint>> outputTrend(@RequestParam(defaultValue = "7") int days) {
        return Result.ok(reportService.outputTrend(days));
    }

    /** OEE 三率（可用性 / 性能 / 质量） */
    @GetMapping("/oee")
    public Result<OeeResult> oee(@RequestParam(defaultValue = "30") int days) {
        return Result.ok(reportService.oee(days));
    }

    /** 可做 SPC 分析的检验项列表 */
    @GetMapping("/spc/items")
    public Result<List<Map<String, Object>>> spcItems() {
        return Result.ok(reportService.spcItems());
    }

    /** SPC 控制图（单值 I 图 + Cp/Cpk） */
    @GetMapping("/spc/chart")
    public Result<SpcChart> spcChart(@RequestParam String itemName,
                                     @RequestParam(defaultValue = "30") int limit) {
        return Result.ok(reportService.spcChart(itemName, limit));
    }
}
