package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Workshop;
import com.yichen.mes.base.service.WorkshopService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 车间管理
 */
@RestController
@RequestMapping("/api/v1/base/workshops")
@RequiredArgsConstructor
public class WorkshopController {

    private final WorkshopService service;

    @GetMapping
    public Result<IPage<Workshop>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<Workshop> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<Workshop> create(@RequestBody Workshop entity) {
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
    public Result<Void> update(@PathVariable Long id, @RequestBody Workshop entity) {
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
