package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** ERP 采购在途响应（与 ERP PurchaseInTransitView 字段一一对应） */
@Data
public class ErpInTransitDto {

    private Long materialId;

    private BigDecimal purchaseOrderQty;

    private BigDecimal requisitionQty;

    private BigDecimal inTransitQty;

    private Integer openOrderCount;
}
