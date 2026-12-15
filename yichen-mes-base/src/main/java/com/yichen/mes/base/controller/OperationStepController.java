package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.OperationStep;
import com.yichen.mes.base.service.OperationStepService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 作业步骤管理
 */
@RestController
@RequestMapping("/api/v1/base/operation-steps")
@RequiredArgsConstructor
public class OperationStepController {

    private final OperationStepService service;

    @GetMapping
    public Result<IPage<OperationStep>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<OperationStep> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<OperationStep> create(@RequestBody OperationStep entity) {
        if (entity.getOperationId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "所属工序不能为空");
        }
        if (entity.getSeq() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "步骤序号不能为空");
        }
        entity.setId(null);
        service.save(entity);
        return Result.ok(entity);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody OperationStep entity) {
        entity.setId(id);
        entity.setOperationId(null); // 所属工序不允许修改
        service.updateById(entity);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.removeById(id);
        return Result.ok();
    }
}
