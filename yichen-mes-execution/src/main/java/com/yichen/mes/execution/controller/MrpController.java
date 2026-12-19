package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.MrpResult;
import com.yichen.mes.execution.service.MrpPlanService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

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
     */
    @GetMapping("/net-demand")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<MrpResult> netDemand(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(mrpPlanService.netDemand(from, to));
    }
}
