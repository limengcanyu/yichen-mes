package com.yichen.mes.execution.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.execution.dto.AtpCheckRequest;
import com.yichen.mes.execution.dto.AtpCheckResult;
import com.yichen.mes.execution.service.AtpCheckService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 交期承诺（M27）：给定物料 + 数量 + 期望交期，回答「最早哪天能交、卡在哪」。
 *
 * <p>用 POST 是因为入参是结构化的多行，不是资源查询；本身只读、不落库。
 * 权限沿用 {@code exe:workorder}（与 MRP/粗能力同一批计划数据，不新增权限种子）。
 */
@RestController
@RequestMapping("/api/v1/execution/atp")
@RequiredArgsConstructor
public class AtpController {

    private final AtpCheckService atpCheckService;

    /**
     * @param request mode = AUTO（先 ATP 后 CTP）/ ATP_ONLY / CTP_ONLY；lines 最多 20 行
     */
    @PostMapping("/check")
    @PreAuthorize("hasAuthority('exe:workorder')")
    public Result<AtpCheckResult> check(@RequestBody AtpCheckRequest request) {
        return Result.ok(atpCheckService.check(request));
    }
}
