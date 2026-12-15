package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.base.entity.Routing;
import com.yichen.mes.base.service.RoutingService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 工艺路线管理
 */
@RestController
@RequestMapping("/api/v1/base/routings")
@RequiredArgsConstructor
public class RoutingController {

    private final RoutingService service;

    @GetMapping
    public Result<IPage<Routing>> list(@RequestParam(defaultValue = "1") long pageNum,
                                      @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize)));
    }

    @GetMapping("/{id}")
    public Result<Routing> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    @PostMapping
    public Result<Routing> create(@RequestBody Routing entity) {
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
    public Result<Void> update(@PathVariable Long id, @RequestBody Routing entity) {
        Routing existing = service.getById(id);
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工艺路线不存在");
        }
        if ("ACTIVE".equals(existing.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "ACTIVE 版本的工艺路线不可修改，请新建版本");
        }
        entity.setId(id);
        entity.setCode(null); // 编码创建后不允许修改
        entity.setRouteVersion(null); // 版本号不可修改
        service.updateById(entity);
        return Result.ok();
    }

    /**
     * 归档：ACTIVE → ARCHIVED（新建版本后作废旧版本的专用入口）
     */
    @PutMapping("/{id}/archive")
    public Result<Void> archive(@PathVariable Long id) {
        Routing existing = service.getById(id);
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工艺路线不存在");
        }
        if (!"ACTIVE".equals(existing.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "只有 ACTIVE 版本可以归档");
        }
        Routing archived = new Routing();
        archived.setId(id);
        archived.setStatus("ARCHIVED");
        service.updateById(archived);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        Routing existing = service.getById(id);
        if (existing != null && "ACTIVE".equals(existing.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "ACTIVE 版本的工艺路线不可删除，请先归档");
        }
        service.removeById(id);
        return Result.ok();
    }
}
