package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.ProductionLine;
import com.yichen.mes.base.service.ProductionLineService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 产线管理
 */
@RestController
@RequestMapping("/api/v1/base/lines")
@RequiredArgsConstructor
public class ProductionLineController {

    private final ProductionLineService service;

    @GetMapping
    public Result<IPage<ProductionLine>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<ProductionLine> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<ProductionLine> create(@RequestBody ProductionLine entity) {
        if (entity.getCode() == null || entity.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "编码不能为空");
        }
        entity.setId(null);
        if (entity.getStatus() == null) {
            entity.setStatus("ENABLED");
        }
        service.save(entity);
        return Result.ok(entity);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody ProductionLine entity) {
        entity.setId(id);
        entity.setCode(null); // 编码创建后不允许修改
        service.updateById(entity);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.removeById(id);
        return Result.ok();
    }
}
