package com.yichen.mes.execution.service;

import com.yichen.mes.execution.dto.RequirementResult;

import java.time.LocalDateTime;
import java.util.List;

/** 跨工单净需求汇总：需求池 → 采购件需求 → 扣已发料与 ERP 结存 → 净需求 */
public interface RequirementPlanService {

    /**
     * @param statuses     纳入需求池的工单状态，空则取未完工五态
     * @param from         计划开工时间下界（可空）
     * @param to           计划开工时间上界（可空）
     * @param onlyShortage 只要净需求 > 0 的行
     */
    RequirementResult plan(List<String> statuses, LocalDateTime from, LocalDateTime to, boolean onlyShortage);
}
