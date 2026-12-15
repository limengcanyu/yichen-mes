package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.ReportRequest;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.service.OperationTaskService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 工序任务执行接口（派工/开工/报工/完工），路径 /api/v1/execution/tasks */
@RestController
@RequestMapping("/api/v1/execution/tasks")
@RequiredArgsConstructor
public class OperationTaskController {

    private final OperationTaskService service;

    @GetMapping("/{id}")
    public Result<OperationTask> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    /** 派工（可同时指定人员/工位/设备） */
    @PostMapping("/{id}/dispatch")
    public Result<OperationTask> dispatch(@PathVariable Long id,
                                          @RequestParam(required = false) Long assigneeId,
                                          @RequestParam(required = false) Long stationId,
                                          @RequestParam(required = false) Long equipmentId) {
        return Result.ok(service.dispatch(id, assigneeId, stationId, equipmentId));
    }

    @PostMapping("/{id}/start")
    public Result<OperationTask> start(@PathVariable Long id) {
        return Result.ok(service.start(id));
    }

    @PostMapping("/{id}/pause")
    public Result<Void> pause(@PathVariable Long id, @RequestParam String reason) {
        service.pause(id, reason);
        return Result.ok();
    }

    @PostMapping("/{id}/resume")
    public Result<Void> resume(@PathVariable Long id) {
        service.resume(id);
        return Result.ok();
    }

    /** 报工（一期提交即确认） */
    @PostMapping("/{id}/reports")
    public Result<com.yichen.mes.execution.entity.WorkReport> report(
            @PathVariable Long id, @Valid @RequestBody ReportRequest request) {
        return Result.ok(service.report(id, request));
    }

    @PostMapping("/{id}/complete")
    public Result<Void> complete(@PathVariable Long id) {
        service.completeTask(id);
        return Result.ok();
    }

    @GetMapping("/{id}/reports")
    public Result<List<com.yichen.mes.execution.entity.WorkReport>> reports(@PathVariable Long id) {
        return Result.ok(service.reports(id));
    }
}
