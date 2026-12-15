package com.yichen.mes.trace.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.trace.service.TraceService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 追溯查询接口，路径 /api/v1/trace */
@RestController
@RequestMapping("/api/v1/trace")
@RequiredArgsConstructor
public class TraceController {

    private final TraceService traceService;

    /** 正向追溯：原料批次 → 下游所有产出批次 */
    @GetMapping("/{batchId}/forward")
    public Result<List<Map<String, Object>>> forward(@PathVariable Long batchId) {
        return Result.ok(traceService.forward(batchId));
    }

    /** 反向追溯：成品批次 → 上游所有投入批次 */
    @GetMapping("/{batchId}/backward")
    public Result<List<Map<String, Object>>> backward(@PathVariable Long batchId) {
        return Result.ok(traceService.backward(batchId));
    }

    /** 谱系图：nodes + edges（D3 结构） */
    @GetMapping("/{batchId}/graph")
    public Result<Map<String, Object>> graph(@PathVariable Long batchId) {
        return Result.ok(traceService.graph(batchId));
    }
}
