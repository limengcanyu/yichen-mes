package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 产成品成本重估结果（M22-B，ERP 返回） */
@Data
public class ErpCostAdjustResponse {
    /** 成本调整单号（CA…） */
    private String docNo;
    private String workOrderNo;
    /** ADJUSTED 已重估 / SKIPPED 差额过小未动账 */
    private String status;
    private BigDecimal quantity;
    private BigDecimal revaluedQty;
    private BigDecimal oldPrice;
    private BigDecimal newPrice;
    private BigDecimal oldAmount;
    private BigDecimal newAmount;
    private BigDecimal diffAmount;
    private BigDecimal balanceQty;
    /** true = 差额 < 0.01，ERP 没动账（金额实际已经一致） */
    private boolean skipped;
    private String skippedReason;
    /** true = 命中 ERP 幂等，回放历史结果 */
    private boolean idempotent;
}
