package com.yichen.mes.openapi.controller;

import com.yichen.mes.common.Result;
import com.yichen.mes.openapi.dto.CostGapBackfillResult;
import com.yichen.mes.openapi.dto.CostGapPage;
import com.yichen.mes.openapi.dto.CostGapRepushResult;
import com.yichen.mes.openapi.service.MaterialCostGapService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 领料成本缺口台账与一键补齐（M107，管理端）。设计见 docs/material-cost-gap-design.md。
 *
 * <p>权限沿用领料（{@code exe:material:issue}）——能发料的人就该能看到自己发的料有没有成本，
 * 不为一个台账再加权限码（AGENTS 坑 49 的三处同改也就省掉了权限那处）。
 */
@RestController
@RequestMapping("/api/v1/execution/issues")
@RequiredArgsConstructor
public class MaterialCostGapController {

    private final MaterialCostGapService gapService;

    @Data
    public static class BackfillRequest {
        /** 可省：省略时自动取台账里的单号（上限 50，超了截断并回传 truncated） */
        private List<String> docNos;
    }

    @GetMapping("/cost-gaps")
    @PreAuthorize("hasAuthority('exe:material:issue')")
    public Result<CostGapPage> page(@RequestParam(defaultValue = "1") long pageNum,
                                    @RequestParam(defaultValue = "20") long pageSize,
                                    @RequestParam(required = false) String docNo,
                                    @RequestParam(required = false) String workOrderDocNo,
                                    @RequestParam(required = false) String materialCode) {
        return Result.ok(gapService.page(pageNum, pageSize, docNo, workOrderDocNo, materialCode));
    }

    @PostMapping("/cost-gaps/backfill")
    @PreAuthorize("hasAuthority('exe:material:issue')")
    public Result<CostGapBackfillResult> backfill(@RequestBody(required = false) BackfillRequest request) {
        return Result.ok(gapService.backfill(request == null ? null : request.getDocNos()));
    }

    /**
     * 一键重推 DEAD 事件（M108）。设计见 docs/cost-gap-repush-design.md。
     * 只重投 MATERIAL_ISSUED，ERP 侧按「单号 + 行号」幂等，不会重复扣库存。
     */
    @PostMapping("/cost-gaps/repush")
    @PreAuthorize("hasAuthority('exe:material:issue')")
    public Result<CostGapRepushResult> repush(@RequestBody(required = false) BackfillRequest request) {
        return Result.ok(gapService.repush(request == null ? null : request.getDocNos()));
    }
}
