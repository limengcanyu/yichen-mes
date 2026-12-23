package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 设备保养任务（M38）：手工建单 + 开工/完成/取消。
 *
 * <p>权限按 MES 现有约定走菜单与路由（{@code base:maint}），base 模块不加方法级鉴权。
 *
 * <p>开工会把设备置 {@code MAINTENANCE} 并落 {@code reason_code=PM} 的计划停机区间（OEE 里算计划停机）。
 */
@RestController
@RequestMapping("/api/v1/base/maint-tasks")
@RequiredArgsConstructor
public class MaintTaskController {

    private final MaintTaskService service;

    @GetMapping
    public Result<IPage<MaintTask>> list(@RequestParam(defaultValue = "1") long pageNum,
                                         @RequestParam(defaultValue = "20") long pageSize,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) Long equipmentId,
                                         @RequestParam(required = false) String taskType) {
        return Result.ok(service.page(pageNum, pageSize, status, equipmentId, taskType));
    }

    @GetMapping("/{id}")
    public Result<MaintTask> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    /** 手工建任务（临时维修，不改任何计划） */
    @PostMapping
    public Result<MaintTask> create(@RequestBody MaintTask task) {
        return Result.ok(service.createManual(task));
    }

    @PostMapping("/{id}/start")
    public Result<Void> start(@PathVariable Long id) {
        service.start(id);
        return Result.ok();
    }

    /** 完成：body {"result":"..."} 必填 */
    @PostMapping("/{id}/finish")
    public Result<Void> finish(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        service.finish(id, body == null ? null : body.get("result"));
        return Result.ok();
    }

    @PostMapping("/{id}/cancel")
    public Result<Void> cancel(@PathVariable Long id) {
        service.cancel(id);
        return Result.ok();
    }
}
