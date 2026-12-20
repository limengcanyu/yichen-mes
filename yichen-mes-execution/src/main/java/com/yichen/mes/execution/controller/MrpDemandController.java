package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.MrpDemandConsumption;
import com.yichen.mes.execution.dto.MrpDemandRequest;
import com.yichen.mes.execution.dto.MrpDemandView;
import com.yichen.mes.execution.service.MrpDemandService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/**
 * MRP 需求池（M25）：预测与独立需求。
 *
 * <p>权限沿用 {@code exe:workorder}（与 {@link MrpController} 同一批计划数据，不新增权限种子）。
 */
@RestController
@RequestMapping("/api/v1/execution/demands")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('exe:workorder')")
public class MrpDemandController {

    private final MrpDemandService service;

    @GetMapping
    public Result<IPage<MrpDemandView>> list(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "20") long pageSize,
            @RequestParam(required = false) String demandType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return Result.ok(service.page(pageNum, pageSize, demandType, status, keyword, from, to));
    }

    @PostMapping
    public Result<MrpDemandView> create(@RequestBody MrpDemandRequest request) {
        return Result.ok(service.create(request));
    }

    @PutMapping("/{id}")
    public Result<MrpDemandView> update(@PathVariable Long id, @RequestBody MrpDemandRequest request) {
        return Result.ok(service.update(id, request));
    }

    @PostMapping("/{id}/activate")
    public Result<Void> activate(@PathVariable Long id) {
        service.activate(id);
        return Result.ok(null);
    }

    @PostMapping("/{id}/cancel")
    public Result<Void> cancel(@PathVariable Long id) {
        service.cancel(id);
        return Result.ok(null);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok(null);
    }

    @GetMapping("/{id}/consumption")
    public Result<MrpDemandConsumption> consumption(@PathVariable Long id) {
        return Result.ok(service.consumption(id));
    }
}
