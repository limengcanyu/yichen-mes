package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * ERP 开放平台库存写结果。
 */
@Data
public class StockWriteResponse {

    private String bizNo;
    private Long materialId;
    private Long warehouseId;
    private BigDecimal quantity;
    /** 变动后的结存数量 */
    private BigDecimal balanceQty;
    /** 实际动到的批次（跨批出库时为逗号串） */
    private String batchNos;
    /** 本笔单位成本（M21-B 引入）：出库为跨批加权均价，入库为落账价 */
    private BigDecimal unitCost;
    /** 本笔成本总额（正数） */
    private BigDecimal costAmount;
    /** true 表示 ERP 幂等命中，本次未重复变动库存 */
    private boolean idempotent;
}
