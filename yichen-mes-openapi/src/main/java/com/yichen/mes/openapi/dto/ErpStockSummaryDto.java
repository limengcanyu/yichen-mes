package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** ERP 按物料汇总的库存（M24-B，与 ERP OpenStockSummaryView 字段一一对应） */
@Data
public class ErpStockSummaryDto {

    private Long materialId;

    /** 非限制可用量（跨仓跨批汇总，不含质检/冻结） */
    private BigDecimal availableQty;

    private BigDecimal qcQty;

    private BigDecimal blockedQty;
}
