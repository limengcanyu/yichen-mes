package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.MrpResult;

import java.time.LocalDate;

/**
 * MRP：需求源是 ERP 待交销售订单行，展开口径复用 {@code BomService.explode}。
 * 毛需求（M24-A）不抵供给；净需求（M24-B）抵减现库存 + 采购在途 / 在制余量。
 * 落单在 M24-C。
 */
public interface MrpPlanService {

    /** 毛需求：交期 [from, to] 内的销售需求展开；from/to 为空按「今天起 30 天」 */
    MrpResult salesDemand(LocalDate from, LocalDate to);

    /** 净需求：毛需求抵减供给（自制件抵库存+在制，采购件抵库存+在途）；未知处置空不入 0 */
    default MrpResult netDemand(LocalDate from, LocalDate to) {
        return netDemand(from, to, 0);
    }

    /**
     * 净需求（M24-D）：安全库存并入需求侧——{@code 净需求 = max(0, 毛需求 + 安全库存 − 供给)}。
     *
     * @param fenceDays 落单围栏天数，<b>只用于统计</b> {@code fencedCount}，不影响任何数量；
     *                  0 或 null = 不限（行为与 M24-B 一致）
     */
    MrpResult netDemand(LocalDate from, LocalDate to, Integer fenceDays);
}
