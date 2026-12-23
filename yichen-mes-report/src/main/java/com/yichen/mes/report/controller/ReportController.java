package com.yichen.mes.report.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.report.dto.DashboardOverview;
import com.yichen.mes.report.dto.EquipmentLossResult;
import com.yichen.mes.report.dto.EquipmentOeeResult;
import com.yichen.mes.report.dto.EquipmentOeeTrendResult;
import com.yichen.mes.report.dto.EquipmentReliabilityResult;
import com.yichen.mes.report.dto.EquipmentSpanView;
import com.yichen.mes.report.dto.OeeResult;
import com.yichen.mes.report.dto.SpcChart;
import com.yichen.mes.report.dto.TrendPoint;
import com.yichen.mes.report.service.ReportService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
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

    /** 设备口径 OEE（采集的真实运行/停机时间，ISO 22400） */
    @GetMapping("/equipment-oee")
    public Result<EquipmentOeeResult> equipmentOee(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) Long equipmentId) {
        return Result.ok(reportService.equipmentOee(from, to, equipmentId));
    }

    /** 单台设备 OEE 逐日趋势 + 达标率（M37）；equipmentId 必填，区间上限 92 天 */
    @GetMapping("/equipment-oee-trend")
    public Result<EquipmentOeeTrendResult> equipmentOeeTrend(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam Long equipmentId) {
        return Result.ok(reportService.equipmentOeeTrend(from, to, equipmentId));
    }

    /** 设备损失瀑布 + 停机原因帕累托（M35） */
    @GetMapping("/equipment-loss")
    public Result<EquipmentLossResult> equipmentLoss(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) Long equipmentId,
            @RequestParam(defaultValue = "60") int minStopSeconds) {
        return Result.ok(reportService.equipmentLoss(from, to, equipmentId, minStopSeconds));
    }

    /** 设备可靠性报表（M41）：MTBF / MTTR / 维修成本 / 点检异常率，纯读聚合 */
    @GetMapping("/equipment-reliability")
    public Result<EquipmentReliabilityResult> equipmentReliability(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) Long equipmentId) {
        return Result.ok(reportService.equipmentReliability(from, to, equipmentId));
    }

    /** 设备状态区间（设备 OEE 明细抽屉） */
    @GetMapping("/equipment-spans")
    public Result<List<EquipmentSpanView>> equipmentSpans(
            @RequestParam Long equipmentId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate to) {
        return Result.ok(reportService.equipmentSpans(equipmentId, from, to));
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
