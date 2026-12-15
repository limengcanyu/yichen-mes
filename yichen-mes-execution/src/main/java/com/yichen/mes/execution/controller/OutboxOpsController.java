package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRetryRequest;
import com.yichen.mes.execution.dto.OutboxRetryResult;
import com.yichen.mes.execution.service.OutboxOpsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** Outbox 运维接口，路径 /api/v1/execution/outbox */
@RestController
@RequestMapping("/api/v1/execution/outbox")
@RequiredArgsConstructor
public class OutboxOpsController {

    private final OutboxOpsService service;

    @GetMapping
    public Result<IPage<OutboxEventView>> page(@RequestParam(defaultValue = "1") long pageNum,
                                               @RequestParam(defaultValue = "20") long pageSize,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) String topic,
                                               @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, status, topic, keyword));
    }

    @GetMapping("/{id}")
    public Result<OutboxEventView> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    @PostMapping("/{id}/retry")
    public Result<Void> retry(@PathVariable Long id) {
        service.retry(id);
        return Result.ok();
    }

    @PostMapping("/retry")
    public Result<OutboxRetryResult> retryBatch(@RequestBody OutboxRetryRequest request) {
        return Result.ok(service.retryBatch(request.getIds()));
    }
}
