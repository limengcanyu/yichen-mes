package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.dto.SubcontractDispatchView;
import com.yichen.mes.openapi.service.SubcontractDispatchService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * M119 委外工序下发：工单详情页的「下发委外」按钮与台账列表。
 *
 * <p>权限沿用 {@code exe:workorder}——下发是工单作业的一部分，不另开权限码
 * （开新码要同步改路由、手写侧栏菜单、角色授权三处，见 AGENTS 坑 49）。</p>
 */
@RestController
@RequestMapping("/api/v1/execution/orders/{workOrderId}/subcontracts")
@RequiredArgsConstructor
public class SubcontractDispatchController {

    private final SubcontractDispatchService service;

    /** 下发该工单全部委外工序（已下发跳过、失败重试） */
    @PostMapping("/dispatch")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<List<SubcontractDispatchView>> dispatch(@PathVariable Long workOrderId) {
        return Result.ok(service.dispatch(workOrderId));
    }

    /** 台账 + ERP 组件待发量 */
    @GetMapping
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<List<SubcontractDispatchView>> list(@PathVariable Long workOrderId) {
        return Result.ok(service.list(workOrderId));
    }
}
