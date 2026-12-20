package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** ERP 待交销售订单行响应（与 ERP OpenSalesItemView 字段一一对应） */
@Data
public class ErpSalesItemDto {

    private String orderNo;

    private Long itemId;

    /** ERP 物料 id（= MES erpMaterialId） */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal orderQty;

    private BigDecimal deliveredQty;

    private BigDecimal openQty;

    private LocalDate deliveryDate;

    private Boolean dateFallback;

    /** 已承诺的交付日（M28）；为空表示尚未承诺 */
    private LocalDate promisedDate;

    private String customerCode;

    private String customerName;

    private BigDecimal price;
}
