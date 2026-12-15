package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.entity.ExceptionEvent;
import com.yichen.mes.execution.service.ExceptionEventService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 异常事件接口，路径 /api/v1/execution/exceptions */
@RestController
@RequestMapping("/api/v1/execution/exceptions")
@RequiredArgsConstructor
public class ExceptionEventController {

    private final ExceptionEventService service;

    @PostMapping
    public Result<ExceptionEvent> open(@RequestBody ExceptionEvent event) {
        event.setId(null);
        event.setStatus(null);
        return Result.ok(service.open(event));
    }

    @PostMapping("/{id}/process")
    public Result<Void> process(@PathVariable Long id) {
        service.process(id);
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    public Result<Void> close(@PathVariable Long id, @RequestParam String resolution) {
        service.close(id, resolution);
        return Result.ok();
    }
}
