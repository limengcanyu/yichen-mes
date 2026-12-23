package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.dto.SpareIssueOutcome;
import com.yichen.mes.base.entity.SpareIssue;
import com.yichen.mes.base.service.SpareIssueService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 设备备件领用（M40）：建草稿 → 出库（逐行打 ERP）→ 成本回写到设备/任务。
 *
 * <p>权限按 MES 现有约定走菜单与路由（{@code base:maint}），base 模块不加方法级鉴权。
 */
@RestController
@RequestMapping("/api/v1/base/spare-issues")
@RequiredArgsConstructor
public class SpareIssueController {

    private final SpareIssueService service;

    @GetMapping
    public Result<IPage<SpareIssue>> list(@RequestParam(defaultValue = "1") long pageNum,
                                          @RequestParam(defaultValue = "20") long pageSize,
                                          @RequestParam(required = false) Long equipmentId,
                                          @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String keyword) {
        return Result.ok(service.page(pageNum, pageSize, equipmentId, status, keyword));
    }

    @GetMapping("/{id}")
    public Result<SpareIssue> get(@PathVariable Long id) {
        return Result.ok(service.detail(id));
    }

    /** 建草稿：头 + 行整单提交（物料必须在 md_material 缓存里） */
    @PostMapping
    public Result<SpareIssue> create(@RequestBody SpareIssue issue) {
        return Result.ok(service.create(issue));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody SpareIssue issue) {
        service.update(id, issue);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        service.delete(id);
        return Result.ok();
    }

    /**
     * 出库：逐行调 ERP，**部分成功也返回 code=0**，由 {@code outcome.failures} 说明哪些行失败。
     *
     * <p>这样前端拿到的是一次性的「N 行成功 / M 行失败」事实，而不是一个吞掉了成功行的异常。
     */
    @PostMapping("/{id}/issue")
    public Result<SpareIssueOutcome> issue(@PathVariable Long id) {
        return Result.ok(service.issue(id));
    }
}
