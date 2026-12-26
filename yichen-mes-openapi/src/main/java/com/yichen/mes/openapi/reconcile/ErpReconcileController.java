package com.yichen.mes.openapi.reconcile;

import com.yichen.mes.common.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * MES ↔ ERP 出入库对账（M106）。
 *
 * <p>路径挂在 {@code /api/v1/report/} 下是为了与页面菜单一致（报表分析 → ERP 对账），
 * 实现放在 openapi 模块是因为它要用 {@code ErpOpenApiClient}——跨系统调用只在这一处。
 */
@RestController
@RequestMapping("/api/v1/report/erp-reconcile")
@RequiredArgsConstructor
public class ErpReconcileController {

    private final ErpReconcileService service;

    /**
     * @param from     起始业务日期（含）
     * @param to       截止业务日期（含），不能晚于今天
     * @param docType  ISSUE / RETURN / COMPLETE，空表示全部
     * @param diffOnly true（默认）只返回不一致的行
     */
    @GetMapping
    public Result<ErpReconcileResult> reconcile(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String docType,
            @RequestParam(defaultValue = "true") boolean diffOnly) {
        return Result.ok(service.reconcile(from, to, docType, diffOnly));
    }
}
