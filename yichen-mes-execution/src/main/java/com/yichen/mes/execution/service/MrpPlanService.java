package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.MrpResult;

import java.time.LocalDate;

/**
 * MRP 毛需求（M24-A）：需求源是 ERP 待交销售订单行，展开口径复用 {@code BomService.explode}。
 * 净需求（抵库存/在途/在制）与落单在 M24-B/C。
 */
public interface MrpPlanService {

    /** 交期 [from, to] 内的销售需求展开；from/to 为空按「今天起 30 天」 */
    MrpResult salesDemand(LocalDate from, LocalDate to);
}
