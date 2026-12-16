package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.entity.BackflushRecord;
import com.yichen.mes.execution.service.BackflushService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 倒冲领料接口：查询工单倒冲流水 + 失败重试 + 差异补领 */
@RestController
@RequestMapping("/api/v1/execution")
@RequiredArgsConstructor
public class BackflushController {

    private final BackflushService backflushService;

    @GetMapping("/orders/{workOrderId}/backflush")
    public Result<List<BackflushRecord>> list(@PathVariable Long workOrderId) {
        return Result.ok(backflushService.listByWorkOrder(workOrderId));
    }

    @PostMapping("/reports/{reportId}/backflush")
    public Result<BackflushRecord> retry(@PathVariable Long reportId) {
        return Result.ok(backflushService.run(reportId));
    }

    /** 差异补领：按工单累计缺口补扣，库存不足只补到能补的量 */
    @PostMapping("/backflush/{id}/supplement")
    public Result<BackflushRecord> supplement(@PathVariable Long id) {
        return Result.ok(backflushService.supplement(id));
    }
}
