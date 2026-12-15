package com.yichen.mes.quality.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.common.Result;
import com.yichen.mes.quality.dto.NcrCreateRequest;
import com.yichen.mes.quality.entity.Ncr;
import com.yichen.mes.quality.service.NcrService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** NCR 不合格品接口，路径 /api/v1/quality/ncr */
@RestController
@RequestMapping("/api/v1/quality/ncr")
@RequiredArgsConstructor
public class NcrController {

    private final NcrService service;

    @GetMapping
    public Result<IPage<Ncr>> list(@RequestParam(defaultValue = "1") long pageNum,
                                   @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<Ncr> get(@PathVariable Long id) {
        return Result.ok(service.get(id));
    }

    @PostMapping
    public Result<Ncr> create(@RequestBody NcrCreateRequest request) {
        return Result.ok(service.create(request));
    }

    @PostMapping("/{id}/review")
    public Result<Void> review(@PathVariable Long id) {
        service.review(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    public Result<Void> reject(@PathVariable Long id, @RequestParam String opinion) {
        service.reject(id, opinion);
        return Result.ok();
    }

    @PostMapping("/{id}/process")
    public Result<Void> process(@PathVariable Long id,
                                @RequestParam String disposition,
                                @RequestParam(required = false) String reviewerId) {
        service.process(id, disposition, reviewerId);
        return Result.ok();
    }

    @PostMapping("/{id}/reinspect")
    public Result<Void> linkReinspection(@PathVariable Long id, @RequestParam Long inspectionOrderId) {
        service.linkReinspection(id, inspectionOrderId);
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    public Result<Void> close(@PathVariable Long id, @RequestParam(required = false) String result) {
        service.close(id, result);
        return Result.ok();
    }
}
