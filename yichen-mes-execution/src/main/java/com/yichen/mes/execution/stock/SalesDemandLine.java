package com.yichen.mes.execution.stock;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * ERP 待交销售订单行（M24-A MRP 的需求源）。
 *
 * <p>materialId 用的是 <b>ERP 物料 id</b>（= MES `md_material.erp_material_id`），与 BOM 行同一口径，
 * 不需要再做本地 id 映射。
 */
@Data
public class SalesDemandLine {

    private String orderNo;

    private Long itemId;

    /** ERP 物料 id */
    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    /** 未交量（订单量 - 已出库量） */
    private BigDecimal openQty;

    /** 需求日（行交期；ERP 侧为空时会退回订单日期） */
    private LocalDate deliveryDate;

    /** 交期是否由订单日期兜底得来 */
    private Boolean dateFallback;

    /**
     * 已承诺的交付日（M28，MES 回写的那个值）；为空表示尚未承诺。
     * 只用于展示与「承诺是否晚于要求」的比对，**不参与 MRP 需求日**。
     */
    private LocalDate promisedDate;
}
