package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.AtpCheckRequest;
import com.yichen.mes.execution.dto.AtpCheckResult;
import com.yichen.mes.execution.dto.SalesOpenItemView;
import com.yichen.mes.execution.dto.SalesPromiseRequest;
import com.yichen.mes.execution.service.AtpCheckService;
import com.yichen.mes.execution.service.SalesPromiseService;
import com.yichen.mes.execution.stock.SalesPromiseResult;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 交期承诺（M27）+ 销售承诺回写（M28）。
 *
 * <p>两组接口放同一个 controller：页面上是同一张「交期承诺」页的两个页签，
 * 「这单要交」→「算哪天能交」→「写回 ERP」是一条动线，拆两个路径只会让前端在两页之间搬数据。
 * 权限沿用 {@code exe:workorder}（与 MRP / 粗能力同一批计划数据，不新增权限种子）。
 */
@RestController
@RequestMapping("/api/v1/execution/atp")
@RequiredArgsConstructor
public class AtpController {

    private final AtpCheckService atpCheckService;
    private final SalesPromiseService salesPromiseService;

    /**
     * @param request mode = AUTO（先 ATP 后 CTP）/ ATP_ONLY / CTP_ONLY；lines 最多 20 行
     */
    @PostMapping("/check")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<AtpCheckResult> check(@RequestBody AtpCheckRequest request) {
        return Result.ok(atpCheckService.check(request));
    }

    /**
     * 待交销售行（M28）：含已承诺日与 MES 物料映射。
     * ERP 不可用时返回 40001，**不返回空列表**——空列表会被读成「订单都交完了」。
     */
    @GetMapping("/open-items")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<List<SalesOpenItemView>> openItems() {
        return Result.ok(salesPromiseService.openItems());
    }

    /** 把算出的承诺日写回 ERP 销售订单行（批量，全成功或全失败） */
    @PostMapping("/promises")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<SalesPromiseResult> promises(@RequestBody SalesPromiseRequest request) {
        return Result.ok(salesPromiseService.promise(request));
    }
}
