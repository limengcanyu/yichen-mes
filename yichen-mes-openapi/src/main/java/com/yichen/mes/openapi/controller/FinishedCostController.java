package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.dto.CostGapRevalueRequest;
import com.yichen.mes.openapi.dto.CostGapRevalueResult;
import com.yichen.mes.openapi.service.FinishedCostGapRevalueService;
import com.yichen.mes.openapi.service.FinishedCostRevaluator;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 产成品成本重估（M22-B，管理端手工触发）。
 *
 * <p>自动重估只在「成本刚补齐、且成品成本还没算准」时触发一次；之后若要按新数据再算，
 * 走这个接口。放在 openapi 模块是因为它要调 ERP——execution 模块不反向依赖集成层。
 */
@RestController
@RequestMapping("/api/v1/execution/orders")
@RequiredArgsConstructor
public class FinishedCostController {

    private final FinishedCostRevaluator revaluator;
    private final FinishedCostGapRevalueService gapRevalueService;

    @PostMapping("/{id}/revalue-cost")
    public Result<FinishedCostRevaluator.Result> revalueCost(@PathVariable Long id) {
        return Result.ok(revaluator.revalue(id));
    }

    /**
     * 完工成本收口（M125）：批量补「ERP 完工入库没拆出材料/人工/费用」的工单。
     *
     * <p>金额一致时 ERP 走 SKIPPED、只回填三列分项，账一分不动；{@code dryRun=true} 只出计划。
     * 入参 {@code docNos} 为空 = 扫全部已完成工单。
     */
    @PostMapping("/revalue-cost-gaps")
    public Result<CostGapRevalueResult> revalueCostGaps(@RequestBody(required = false) CostGapRevalueRequest request) {
        return Result.ok(gapRevalueService.run(request));
    }
}
