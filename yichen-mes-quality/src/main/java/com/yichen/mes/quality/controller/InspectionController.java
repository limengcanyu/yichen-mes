package com.yichen.mes.quality.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.common.Result;
import com.yichen.mes.quality.dto.ItemRequest;
import com.yichen.mes.quality.dto.JudgeRequest;
import com.yichen.mes.quality.entity.InspectionItem;
import com.yichen.mes.quality.entity.InspectionOrder;
import com.yichen.mes.quality.entity.InspectionPlan;
import com.yichen.mes.quality.service.InspectionService;
import com.yichen.mes.quality.service.impl.InspectionPlanService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

/** 检验接口，路径 /api/v1/quality */
@RestController
@RequestMapping("/api/v1/quality")
@RequiredArgsConstructor
public class InspectionController {

    private final InspectionService inspectionService;
    private final InspectionPlanService planService;

    // ---- 检验计划 ----
    @GetMapping("/plans")
    public Result<IPage<InspectionPlan>> plans(@RequestParam(defaultValue = "1") long pageNum,
                                               @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(planService.page(new Page<>(pageNum, pageSize)));
    }

    @PostMapping("/plans")
    public Result<InspectionPlan> createPlan(@RequestBody InspectionPlan plan) {
        plan.setId(null);
        return Result.ok(planService.create(plan));
    }

    // ---- 检验单 ----
    @GetMapping("/orders")
    public Result<IPage<InspectionOrder>> orders(@RequestParam(defaultValue = "1") long pageNum,
                                                 @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(inspectionService.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/orders/{id}")
    public Result<InspectionOrder> order(@PathVariable Long id) {
        return Result.ok(inspectionService.getById(id));
    }

    @GetMapping("/orders/by-task/{taskId}")
    public Result<List<InspectionOrder>> byTask(@PathVariable Long taskId) {
        return Result.ok(inspectionService.list(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<InspectionOrder>lambdaQuery()
                        .eq(InspectionOrder::getOperationTaskId, taskId)));
    }

    /** 创建检验单（可绑定工单/工序任务） */
    @PostMapping("/orders")
    public Result<InspectionOrder> create(@RequestParam Long planId,
                                          @RequestParam(required = false) Long workOrderId,
                                          @RequestParam(required = false) Long operationTaskId,
                                          @RequestParam(required = false) String batchNo,
                                          @RequestParam(required = false) BigDecimal sampleQty,
                                          @RequestParam(required = false) String inspectorId) {
        return Result.ok(inspectionService.create(planId, workOrderId, operationTaskId,
                batchNo, sampleQty, inspectorId));
    }

    @PostMapping("/orders/{id}/start")
    public Result<Void> start(@PathVariable Long id) {
        inspectionService.start(id);
        return Result.ok();
    }

    @PostMapping("/orders/{id}/items")
    public Result<Void> recordItems(@PathVariable Long id, @RequestBody List<ItemRequest> items) {
        inspectionService.recordItems(id, items);
        return Result.ok();
    }

    @GetMapping("/orders/{id}/items")
    public Result<List<InspectionItem>> items(@PathVariable Long id) {
        return Result.ok(planService.items(id));
    }

    @PostMapping("/orders/{id}/judge")
    public Result<Void> judge(@PathVariable Long id, @RequestBody JudgeRequest request) {
        inspectionService.judge(id, request);
        return Result.ok();
    }

    @PostMapping("/orders/{id}/confirm")
    public Result<Void> confirm(@PathVariable Long id,
                                @RequestParam(required = false) Long reviewerId) {
        inspectionService.confirm(id, reviewerId);
        return Result.ok();
    }

    @PostMapping("/orders/{id}/reinspect")
    public Result<InspectionOrder> reinspect(@PathVariable Long id) {
        return Result.ok(inspectionService.reinspect(id));
    }
}
