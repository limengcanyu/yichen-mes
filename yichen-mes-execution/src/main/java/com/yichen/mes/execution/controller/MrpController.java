package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.MrpReleaseRequest;
import com.yichen.mes.execution.dto.MrpReleaseResult;
import com.yichen.mes.execution.dto.MrpReleaseView;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.dto.RcpView;
import com.yichen.mes.execution.service.MrpPlanService;
import com.yichen.mes.execution.service.MrpReleaseService;
import com.yichen.mes.execution.service.RoughCutService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * MRP 毛需求（M24-A）：销售订单 → 自制件 / 采购件两张毛需求清单。
 *
 * <p>权限沿用 {@code exe:workorder}（与净需求同一批计划数据，不新增权限种子）。
 */
@RestController
@RequestMapping("/api/v1/execution/mrp")
@RequiredArgsConstructor
public class MrpController {

    private final MrpPlanService mrpPlanService;
    private final MrpReleaseService mrpReleaseService;
    private final RoughCutService roughCutService;

    @GetMapping("/sales-demand")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<MrpResult> salesDemand(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(mrpPlanService.salesDemand(from, to));
    }

    /**
     * 净需求（M24-B）：毛需求抵减现库存 + 采购在途 / 在制余量。
     * 库存/在途未知时对应行 netQty=null（不显示 0，更不能当库存为 0 下单）。
     *
     * <p>{@code fenceDays}（M24-D）只用来算统计里的「围栏外」行数，不影响任何数量——
     * 远期缺口照常显示，围栏只在落单入口生效。
     */
    @GetMapping("/net-demand")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<MrpResult> netDemand(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Integer fenceDays) {
        return Result.ok(mrpPlanService.netDemand(from, to, fenceDays));
    }

    /**
     * 落单（M24-C）：净需求 → 工单草稿（自制件）+ 请购单（采购件）。
     *
     * <p>只到草稿态；未知行（库存/在途查不到）不落单。失败可用 {@code releaseNo} 同号重试。
     */
    @PostMapping("/release")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<MrpReleaseResult> release(@RequestBody MrpReleaseRequest request) {
        return Result.ok(mrpReleaseService.release(request));
    }

    /** 最近落单批次（页面「落单记录」） */
    @GetMapping("/releases")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<List<MrpReleaseView>> releases(@RequestParam(defaultValue = "10") int limit) {
        return Result.ok(mrpReleaseService.recent(limit));
    }

    /**
     * 粗能力（RCCP，M26）：净需求 + 已落单未排程工单 → 资源组（工位类型）× 日期的负荷。
     *
     * <p>只读、不落库；净需求直接复用 {@link MrpPlanService#netDemand}，不重算 BOM。
     * 与 APS 产能负荷图按「工序」互补（那边是已排程的工位负荷）。
     */
    @GetMapping("/rough-cut")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<RcpView> roughCut(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Boolean onlyKey,
            @RequestParam(required = false) Boolean includeUnscheduled) {
        return Result.ok(roughCutService.load(from, to, onlyKey, includeUnscheduled));
    }
}
