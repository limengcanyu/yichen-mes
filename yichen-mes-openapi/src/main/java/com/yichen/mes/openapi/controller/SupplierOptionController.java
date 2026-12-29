package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.client.ErpCallException;
import com.yichen.mes.openapi.client.ErpOpenApiClient;
import com.yichen.mes.openapi.dto.ErpSupplierDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 供应商下拉代理（M118）：前端不直连 ERP，appKey/secret 只在服务端（与序列号、库存同一条路）。
 *
 * <p>MES 不建供应商镜像（设计 D2）：这里只做透传，ERP 拉不到时**降级为空列表**并记日志，
 * 工序页给「暂时拉不到」的提示——不因为供应商主数据抖动就让人没法保存工序。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/base/suppliers")
@RequiredArgsConstructor
public class SupplierOptionController {

    private final ErpOpenApiClient client;

    @GetMapping("/options")
    @PreAuthorize("hasAnyAuthority('base:routing','base:bom','pur:requisition')")
    public Result<List<ErpSupplierDto>> options(@RequestParam(required = false) String keyword) {
        try {
            return Result.ok(client.fetchSuppliers(keyword));
        } catch (ErpCallException e) {
            log.warn("供应商下拉拉取失败，降级为空列表：{}", e.getMessage());
            return Result.ok(List.of());
        }
    }
}
