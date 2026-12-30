package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 批量收口里单张工单的处置结果（M125）。
 */
@Data
public class CostGapRevalueRow {

    private String docNo;

    /** REVALUE / SKIP / FAIL */
    private String action;

    private String reason;

    /** 目标成本（材料+人工+制造费用）；成本未归集时为 null */
    private BigDecimal amount;

    private BigDecimal finishedCostAmount;

    /** ERP 侧该工单未拆分项的入库行数 */
    private long unsplitCount;

    /** ERP 侧未拆部分的成本金额 */
    private BigDecimal unsplitAmount;
}
