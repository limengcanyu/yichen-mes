package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Operation;
import com.yichen.mes.base.service.OperationService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 工序管理
 */
@RestController
@RequestMapping("/api/v1/base/operations")
@RequiredArgsConstructor
public class OperationController {

    private final OperationService service;

    @GetMapping
    public Result<IPage<Operation>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize,
                                      @RequestParam(required = false) Long routingId) {
        // routingId 可选：BOM 编辑页按路线取工序做「投入工序」下拉
        // 注意：必须是 LambdaQueryWrapper，不能用 service.lambdaQuery()（chain wrapper 不支持分页插件的 sqlFirst 求值，直接 500）
        var query = Wrappers.<Operation>lambdaQuery();
        if (routingId != null) {
            query.eq(Operation::getRoutingId, routingId);
        }
        query.orderByAsc(Operation::getSeq);
        return Result.ok(service.page(new Page<>(pageNum, pageSize), query));
    }

    @GetMapping("/{id}")
    public Result<Operation> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<Operation> create(@RequestBody Operation entity) {
        if (entity.getCode() == null || entity.getCode().isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "编码不能为空");
        }
        entity.setId(null);
        if (entity.getStatus() == null) {
            entity.setStatus("DRAFT");
        }
        service.save(entity);
        return Result.ok(entity);
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody Operation entity) {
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
