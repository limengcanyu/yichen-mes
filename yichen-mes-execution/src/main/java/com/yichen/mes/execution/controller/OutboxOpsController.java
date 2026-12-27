package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.OutboxEventView;
import com.yichen.mes.execution.dto.OutboxRepushRequest;
import com.yichen.mes.execution.dto.OutboxRepushResult;
import com.yichen.mes.execution.dto.OutboxRetryRequest;
import com.yichen.mes.execution.dto.OutboxRetryResult;
import com.yichen.mes.execution.dto.OutboxSummaryView;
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

    /**
     * 四态总数 + 按主题透视（M110）。
     *
     * <p>字面量路径优先于 {@code /{id}}（Spring 的路径匹配按 specificity 排序），
     * 不会出现「/summary 被当成 id 解析」的问题。
     */
    @GetMapping("/summary")
    public Result<OutboxSummaryView> summary() {
        return Result.ok(service.summary());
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

    /** 一键重推死信（M110）：重置 + 同步投递一轮 + 回查结果 */
    @PostMapping("/repush")
    public Result<OutboxRepushResult> repush(@RequestBody(required = false) OutboxRepushRequest request) {
        return Result.ok(service.repush(request));
    }
}
