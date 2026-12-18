package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 工单人工成本聚合结果（M22-C-1），由 {@code WorkReportMapper.aggregateLabor} 一次查出。
 * 别名映射到实体字段，不是对外 DTO。
 */
@Data
public class LaborCostRow {

    /** 有效报工工时（分钟） */
    private Integer minutes;

    /** 人工成本（元，四位） */
    private BigDecimal amount;

    /** 报工时没填工时的次数（提示用，不阻断任何流程） */
    private Integer missingCount;

    /** 有工时但费率为 0 的分钟数（提示用：这段时间没折算成钱） */
    private Integer unratedMinutes;
}
