package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 产成品成本重估请求（M22-B 起，C-3 分项化；对应 ERP {@code POST /open/v1/inventory/cost-adjust}）。
 *
 * <p>MES 只说「哪张工单、成本多少」：入库量、在手量、台账行全在 ERP，
 * 跨系统传这些数只会在出库之后对不上。
 *
 * <p>{@code targetAmount} 是参与计算的总额；材料 / 人工 / 费用是明细，只用于 ERP 单据留痕，
 * 不影响差额（ERP 侧会校验三项和与总额差 ≤ 0.01）。
 */
@Data
public class ErpCostAdjustRequest {

    /** 幂等键，约定 CA:{工单号}:{目标金额}；金额补齐后变了就是新请求 */
    private String idempotencyKey;

    /** MES 工单号（= ERP 完工入库流水的 biz_no） */
    private String workOrderNo;

    /** 目标总成本 = 材料 + 人工 + 制造费用（>0），不是单价 */
    private BigDecimal targetAmount;

    /** 材料成本明细（仅留痕） */
    private BigDecimal materialCostAmount;

    /** 人工成本明细（仅留痕） */
    private BigDecimal laborCostAmount;

    /** 制造费用明细（仅留痕） */
    private BigDecimal overheadCostAmount;
}
