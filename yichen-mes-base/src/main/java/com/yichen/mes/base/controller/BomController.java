package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.dto.BomCreateRequest;
import com.yichen.mes.base.dto.BomDetail;
import com.yichen.mes.base.dto.BomExplodeResult;
import com.yichen.mes.base.dto.BomView;
import com.yichen.mes.base.service.BomService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

/**
 * 制造 BOM：CRUD + 发布/归档/复制。
 * 设计与校验规则见 docs/bom-design.md。
 */
@RestController
@RequestMapping("/api/v1/base/boms")
@RequiredArgsConstructor
public class BomController {

    private final BomService service;

    @GetMapping
    public Result<IPage<BomView>> page(@RequestParam(defaultValue = "1") long pageNum,
                                       @RequestParam(defaultValue = "20") long pageSize,
                                       @RequestParam(required = false) String status,
                                       @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, status, keyword));
    }

    @GetMapping("/{id}")
    public Result<BomDetail> detail(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    @PostMapping
    public Result<BomDetail> create(@RequestBody BomCreateRequest request) {
        return Result.ok(service.create(request));
    }

    @PutMapping("/{id}")
    public Result<BomDetail> update(@PathVariable Long id, @RequestBody BomCreateRequest request) {
        return Result.ok(service.update(id, request));
    }

    /** 多级展开：按 qty 个产出算整棵树的需求（只读） */
    @GetMapping("/{id}/explode")
    public Result<BomExplodeResult> explode(@PathVariable Long id,
                                            @RequestParam(required = false) BigDecimal qty) {
        return Result.ok(service.explode(id, qty));
    }

    @PostMapping("/{id}/publish")
    public Result<Void> publish(@PathVariable Long id) {
        service.publish(id);
        return Result.ok();
    }

    @PostMapping("/{id}/archive")
    public Result<Void> archive(@PathVariable Long id) {
        service.archive(id);
        return Result.ok();
    }

    @PostMapping("/{id}/copy")
    public Result<BomDetail> copy(@PathVariable Long id,
                                  @RequestParam(required = false) String bomVersion) {
        return Result.ok(service.copy(id, bomVersion));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.deleteDraft(id);
        return Result.ok();
    }
}
