package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.dto.SubcontractReceiptCreateRequest;
import com.yichen.mes.openapi.dto.SubcontractReceiptView;
import com.yichen.mes.openapi.service.SubcontractReceiptService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * M120 委外收货：工单抽屉委外区的「收货」按钮与收货台账。
 *
 * <p>权限沿用 {@code exe:workorder}——收货是工单作业的一部分，不另开权限码（开新码要同步改路由、
 * 手写侧栏菜单、角色授权三处，见 AGENTS 坑 49）。</p>
 */
@RestController
@RequestMapping("/api/v1/execution/orders/{workOrderId}/subcontracts")
@RequiredArgsConstructor
public class SubcontractReceiptController {

    private final SubcontractReceiptService service;

    /** 收货（同步调 ERP；ERP 成功才落台账） */
    @PostMapping("/receipts")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<SubcontractReceiptView> receipt(@PathVariable Long workOrderId,
                                                  @RequestBody SubcontractReceiptCreateRequest request) {
        return Result.ok(service.receipt(request));
    }

    /** 收货台账（倒序） */
    @GetMapping("/receipts")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<List<SubcontractReceiptView>> list(@PathVariable Long workOrderId) {
        return Result.ok(service.list(workOrderId));
    }
}
