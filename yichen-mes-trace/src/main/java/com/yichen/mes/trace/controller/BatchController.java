package com.yichen.mes.trace.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.common.Result;
import com.yichen.mes.trace.dto.BatchCreateRequest;
import com.yichen.mes.trace.dto.ConsumeRequest;
import com.yichen.mes.trace.entity.Batch;
import com.yichen.mes.trace.entity.GenealogyEdge;
import com.yichen.mes.trace.service.BatchService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 批次台账接口，路径 /api/v1/trace/batches */
@RestController
@RequestMapping("/api/v1/trace/batches")
@RequiredArgsConstructor
public class BatchController {

    private final BatchService service;

    @GetMapping
    public Result<IPage<Batch>> list(@RequestParam(defaultValue = "1") long pageNum,
                                     @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<Batch> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @GetMapping("/by-no/{batchNo}")
    public Result<Batch> getByNo(@PathVariable String batchNo) {
        return Result.ok(service.getByBatchNo(batchNo));
    }

    @PostMapping
    public Result<Batch> create(@Valid @RequestBody BatchCreateRequest request) {
        return Result.ok(service.create(request));
    }

    @PostMapping("/{id}/lock")
    public Result<Void> lock(@PathVariable Long id) {
        service.lock(id);
        return Result.ok();
    }

    @PostMapping("/{id}/unlock")
    public Result<Void> unlock(@PathVariable Long id) {
        service.unlock(id);
        return Result.ok();
    }

    @PostMapping("/{id}/expire")
    public Result<Void> expire(@PathVariable Long id) {
        service.expire(id);
        return Result.ok();
    }

    /** 投料消耗：扣减批次剩余数量并写谱系边 */
    @PostMapping("/consume")
    public Result<GenealogyEdge> consume(@Valid @RequestBody ConsumeRequest request) {
        return Result.ok(service.consume(request));
    }

    /** 产出成品批次：创建 PRODUCT 批次并写投入→产出的谱系边 */
    @PostMapping("/produce")
    public Result<Batch> produce(@RequestBody ProduceRequest request) {
        return Result.ok(service.produce(request.getMaterialCode(), request.getQty(),
                request.getWorkOrderId(), request.getInputBatchIds()));
    }
}
