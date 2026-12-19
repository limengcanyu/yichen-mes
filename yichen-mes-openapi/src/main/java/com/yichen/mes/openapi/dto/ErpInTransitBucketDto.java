package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** ERP 采购在途按到货日分档响应（与 ERP PurchaseInTransitBucketView 字段一一对应） */
@Data
public class ErpInTransitBucketDto {

    private Long materialId;

    /** null = 未指定交期（历史 PO/PR、手工急件），调用方归「无日期供给」 */
    private LocalDate dueDate;

    private BigDecimal purchaseOrderQty;

    private BigDecimal requisitionQty;

    private BigDecimal qty;
}
