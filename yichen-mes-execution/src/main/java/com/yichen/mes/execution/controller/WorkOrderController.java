package com.yichen.mes.execution.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.mes.common.BusinessException;
import com.yichen.mes.common.ErrorCode;
import com.yichen.mes.common.Result;
import com.yichen.mes.execution.entity.OperationTask;
import com.yichen.mes.execution.dto.MaterialSuggest;
import com.yichen.mes.execution.dto.SubOrderResult;
import com.yichen.mes.execution.dto.ShortageCheck;
import com.yichen.mes.execution.dto.WorkOrderCompleteRequest;
import com.yichen.mes.execution.dto.WorkOrderSerialSummary;
import com.yichen.mes.execution.dto.MaterialVarianceView;
import com.yichen.mes.execution.service.BackflushGapCalculator;
import com.yichen.mes.execution.service.MaterialVarianceService;
import com.yichen.mes.execution.entity.WorkOrder;
import com.yichen.mes.execution.service.MaterialSuggestService;
import com.yichen.mes.execution.service.ShortageCheckService;
import com.yichen.mes.execution.service.WorkOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 工单执行接口，路径 /api/v1/execution/orders */
@RestController
@RequestMapping("/api/v1/execution/orders")
@RequiredArgsConstructor
public class WorkOrderController {

    private final WorkOrderService service;
    private final MaterialSuggestService suggestService;
    private final ShortageCheckService shortageCheckService;
    private final MaterialVarianceService materialVarianceService;
    private final BackflushGapCalculator backflushGapCalculator;

    @GetMapping
    public Result<IPage<WorkOrder>> list(@RequestParam(defaultValue = "1") long pageNum,
                                         @RequestParam(defaultValue = "20") long pageSize) {
        return Result.ok(service.page(new Page<>(pageNum, pageSize),
                Wrappers.<WorkOrder>lambdaQuery().orderByDesc(WorkOrder::getCreatedTime)
                        .orderByDesc(WorkOrder::getId)));
    }

    @GetMapping("/{id}")
    public Result<WorkOrder> get(@PathVariable Long id) {
        return Result.ok(service.getById(id));
    }

    /** 齐套检查：按 BOM 需求对比 ERP 领料仓结存（库存未知不算缺料） */
    @GetMapping("/{id}/shortage-check")
    public Result<ShortageCheck> shortageCheck(@PathVariable Long id) {
        return Result.ok(shortageCheckService.check(id));
    }

    /** 按工单 BOM 生成领料建议（只算不落库，页面填表用） */
    @GetMapping("/{id}/material-suggest")
    public Result<MaterialSuggest> materialSuggest(@PathVariable Long id) {
        return Result.ok(suggestService.suggest(id));
    }

    /** 用料差异：ACTIVE BOM 标准需求 vs 实耗（已发 − 已退），BOM 外领料单列 */
    @GetMapping("/{id}/material-variance")
    public Result<MaterialVarianceView> materialVariance(@PathVariable Long id) {
        return Result.ok(materialVarianceService.byWorkOrder(id));
    }

    @PostMapping
    public Result<WorkOrder> create(@RequestBody WorkOrder order) {
        order.setId(null);
        order.setDocNo(null);
        order.setStatus(null);
        return Result.ok(service.create(order));
    }

    /** 按 BOM 递归展开生成半成品子工单（同父同件幂等，replan 时重算未开工子单数量） */
    @PostMapping("/{id}/sub-orders")
    public Result<SubOrderResult> explodeSubOrders(@PathVariable Long id,
                                                   @RequestParam(defaultValue = "false") boolean replan) {
        return Result.ok(service.explodeSubOrders(id, replan));
    }

    /** 直接下级子工单 */
    @GetMapping("/{id}/sub-orders")
    public Result<List<WorkOrder>> subOrders(@PathVariable Long id) {
        return Result.ok(service.subOrders(id));
    }

    @PostMapping("/{id}/schedule")
    public Result<Void> schedule(@PathVariable Long id) {
        service.schedule(id);
        return Result.ok();
    }

    /** 下达：按工艺路线展开工序任务，返回任务列表 */
    @PostMapping("/{id}/release")
    public Result<List<OperationTask>> release(@PathVariable Long id,
                                               @RequestParam(defaultValue = "false") boolean force) {
        return Result.ok(service.release(id, force));
    }

    @PostMapping("/{id}/cancel")
    public Result<Void> cancel(@PathVariable Long id) {
        service.cancel(id);
        return Result.ok();
    }

    /** 挂起（exceptionId 为已登记的异常事件） */
    @PostMapping("/{id}/hold")
    public Result<Void> hold(@PathVariable Long id, @RequestParam Long exceptionId) {
        service.hold(id, exceptionId);
        return Result.ok();
    }

    /** 恢复（exceptionId 必须已 CLOSED） */
    @PostMapping("/{id}/resume")
    public Result<Void> resume(@PathVariable Long id, @RequestParam Long exceptionId) {
        service.resume(id, exceptionId);
        return Result.ok();
    }

    /**
     * 完工：force=true 时跳过倒冲缺口校验（缺口写异常事件 + 备注留痕）。
     *
     * <p>M66 起 body 可带 {@code serialNos}（逗号/分号/换行分隔）；整体可以不传 ——
     * 老前端、老脚本的裸 POST 行为不变，按序列号管理的物料此时会在服务端被「请填写 N 个序列号」拦下。
     */
    @PostMapping("/{id}/complete")
    public Result<Void> complete(@PathVariable Long id,
                                 @RequestParam(required = false, defaultValue = "false") boolean force,
                                 @RequestBody(required = false) WorkOrderCompleteRequest request) {
        service.complete(id, force, request == null ? null : request.getSerialNos());
        return Result.ok();
    }

    /** 本单序列号汇总（M66）：完工前判断要不要弹采号框，详情里展示已申报的号 */
    @GetMapping("/{id}/serials")
    public Result<WorkOrderSerialSummary> serials(@PathVariable Long id) {
        return Result.ok(service.serialSummary(id));
    }

    @PostMapping("/{id}/close")
    public Result<Void> close(@PathVariable Long id) {
        service.close(id);
        return Result.ok();
    }

    @GetMapping("/{id}/tasks")
    public Result<List<OperationTask>> tasks(@PathVariable Long id) {
        return Result.ok(service.tasks(id));
    }

    /** 未清倒冲缺口：与完工校验同一个计算器，页面看到的缺口和点完工被拦的原因永远一致 */
    @GetMapping("/{id}/backflush/gap")
    public Result<List<BackflushGapCalculator.Gap>> backflushGap(@PathVariable Long id) {
        WorkOrder order = service.getById(id);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return Result.ok(backflushGapCalculator.gaps(order));
    }

    private WorkOrder mustGet(Long id) {
        WorkOrder order = service.getById(id);
        if (order == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "工单不存在");
        }
        return order;
    }
}
