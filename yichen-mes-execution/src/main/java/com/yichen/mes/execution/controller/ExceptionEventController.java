package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.AndonBoardView;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.service.ExceptionEventService;
import com.yichen.mes.execution.service.impl.ExceptionEventServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * 异常事件 / 安灯呼叫接口，路径 /api/v1/execution/exceptions。
 * <p>
 * 权限沿用 `exe:workorder`（与 MRP/ATP 等计划类接口同口径，不新增权限种子）；
 * 类级注解是 M32 补的——此前这三个端点完全没有鉴权。
 */
@RestController
@RequestMapping("/api/v1/execution/exceptions")
@RequiredArgsConstructor
@PreAuthorize("hasAuthority('exe:workorder')")
public class ExceptionEventController {

    private final ExceptionEventService service;

    /** 呼叫/登记：HTTP 入口一律按「人工呼叫」处理（系统链路走 Service，不经这里） */
    @PostMapping
    public Result<ExceptionEvent> open(@RequestBody ExceptionEvent event) {
        event.setId(null);
        event.setStatus(null);
        if (event.getSource() == null || event.getSource().isBlank()) {
            event.setSource(ExceptionEventServiceImpl.SOURCE_MANUAL);
        }
        return Result.ok(service.open(event));
    }

    /** 认领（首次认领写响应时间与响应人） */
    @PostMapping("/{id}/process")
    public Result<Void> process(@PathVariable Long id) {
        service.process(id);
        return Result.ok();
    }

    /** 关闭（处理结果必填；OPEN 可直接关闭，误报不必先认领） */
    @PostMapping("/{id}/close")
    public Result<Void> close(@PathVariable Long id, @RequestParam String resolution) {
        service.close(id, resolution);
        return Result.ok();
    }

    /** 安灯看板：未关闭呼叫 + 今日统计 */
    @GetMapping("/andon")
    public Result<AndonBoardView> andon(@RequestParam(required = false) Long stationId) {
        return Result.ok(service.board(stationId));
    }
}
