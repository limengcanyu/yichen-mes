package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.service.MaterialCostBackfillService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 领料成本回填（M21-B，管理端）：M21-B 上线前发料/退料的单据没有金额，按单号从 ERP 补。
 * 权限沿用领料（exe:material:issue）。
 */
@RestController
@RequestMapping("/api/v1/execution/issues")
@RequiredArgsConstructor
public class MaterialCostController {

    private final MaterialCostBackfillService backfillService;

    @Data
    public static class BackfillRequest {
        /** 领料单（MB/MR）或退料单（RT）单号，最多 50 个 */
        private List<String> docNos;
    }

    @PostMapping("/backfill-cost")
    @PreAuthorize("hasAuthority('exe:material:issue')")
    public Result<MaterialCostBackfillService.Result> backfillCost(@RequestBody BackfillRequest request) {
        return Result.ok(backfillService.backfill(request == null ? null : request.getDocNos()));
    }
}
