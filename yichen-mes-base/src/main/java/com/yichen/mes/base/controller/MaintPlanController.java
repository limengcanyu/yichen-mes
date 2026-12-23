package com.yichen.mes.base.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.mes.base.dto.MaintDueRow;
import com.yichen.mes.base.entity.MaintPlan;
import com.yichen.mes.base.entity.MaintTask;
import com.yichen.mes.base.service.MaintPlanService;
import com.yichen.mes.base.service.MaintTaskService;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 设备保养计划（M38）：计划 CRUD + 到期看板 + 从计划生成任务。
 *
 * <p>权限按 MES 现有约定走菜单与路由（{@code base:maint}），base 模块不加方法级鉴权——
 * 与设备台账/日历/工位等页面一致（base 不依赖 framework/spring-security）。
 */
@RestController
@RequestMapping("/api/v1/base/maint-plans")
@RequiredArgsConstructor
public class MaintPlanController {

    private final MaintPlanService planService;
    private final MaintTaskService taskService;

    @GetMapping
    public Result<IPage<MaintPlan>> list(@RequestParam(defaultValue = "1") long pageNum,
                                         @RequestParam(defaultValue = "20") long pageSize,
                                         @RequestParam(required = false) Long equipmentId,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) String keyword) {
        return Result.ok(planService.page(pageNum, pageSize, equipmentId, status, keyword));
    }

    /** 到期看板：ONLY=OVERDUE / DUE_SOON，空=全部启用计划 */
    @GetMapping("/due")
    public Result<List<MaintDueRow>> due(@RequestParam(required = false) String only) {
        return Result.ok(planService.dueView(only));
    }

    @GetMapping("/{id}")
    public Result<MaintPlan> get(@PathVariable Long id) {
        return Result.ok(planService.mustGet(id));
    }

    @PostMapping
    public Result<MaintPlan> create(@RequestBody MaintPlan plan) {
        return Result.ok(planService.createPlan(plan));
    }

    @PutMapping("/{id}")
    public Result<Void> update(@PathVariable Long id, @RequestBody MaintPlan plan) {
        plan.setId(id);
        plan.setEquipmentId(plan.getEquipmentId() == null ? planService.mustGet(id).getEquipmentId() : plan.getEquipmentId());
        planService.updatePlan(plan);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        if (taskService.count(com.baomidou.mybatisplus.core.toolkit.Wrappers.<MaintTask>lambdaQuery()
                .eq(MaintTask::getPlanId, id)
                .in(MaintTask::getStatus, "OPEN", "IN_PROGRESS")) > 0) {
            throw new BusinessException(ErrorCode.ILLEGAL_TRANSITION, "该计划还有未完成的保养任务，请先完成或取消");
        }
        planService.removeById(id);
        return Result.ok();
    }

    /** 从计划生成任务（幂等：已有在途任务时返回那一张并带 reused=true） */
    @PostMapping("/{id}/tasks")
    public Result<MaintTask> generateTask(@PathVariable Long id) {
        return Result.ok(taskService.generateFromPlan(id));
    }
}
