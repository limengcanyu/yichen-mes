package com.yichen.mes.trace.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.trace.dto.SerialTraceView;
import com.yichen.mes.trace.dto.WorkOrderSerialTrace;
import com.yichen.mes.trace.service.SerialTraceService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 序列号追溯（M67），路径挂既有 /api/v1/trace 下，权限复用「批次追溯」的 tra:batch，不新增权限码。
 */
@RestController
@RequestMapping("/api/v1/trace")
@RequiredArgsConstructor
public class SerialTraceController {

    private final SerialTraceService serialTraceService;

    /** 按号查：这件作为用料 / 作为产出各在哪儿 */
    @GetMapping("/serials/{serialNo}")
    @PreAuthorize("hasAuthority('tra:batch')")
    public Result<SerialTraceView> bySerial(@PathVariable String serialNo) {
        return Result.ok(serialTraceService.bySerial(serialNo));
    }

    /** 按工单查：领用料号 + 报工成品号 + 缺口 */
    @GetMapping("/work-orders/{docNo}/serials")
    @PreAuthorize("hasAuthority('tra:batch')")
    public Result<WorkOrderSerialTrace> byWorkOrder(@PathVariable String docNo) {
        return Result.ok(serialTraceService.byWorkOrder(docNo));
    }
}
