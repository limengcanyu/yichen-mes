package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 产成品成本重估请求（M22-B，对应 ERP {@code POST /open/v1/inventory/cost-adjust}）。
 *
 * <p>MES 只说「哪张工单、材料成本总额多少」：入库量、在手量、台账行全在 ERP，
 * 跨系统传这些数只会在出库之后对不上。
 */
@Data
public class ErpCostAdjustRequest {

    /** 幂等键，约定 CA:{工单号}:{目标金额}；金额补齐后变了就是新请求 */
    private String idempotencyKey;

    /** MES 工单号（= ERP 完工入库流水的 biz_no） */
    private String workOrderNo;

    /** 目标材料成本总额（>0），不是单价 */
    private BigDecimal materialCostAmount;
}
