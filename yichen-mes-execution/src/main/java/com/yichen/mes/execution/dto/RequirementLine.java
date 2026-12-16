package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 净需求清单的一行（对应 SAP MD04 的一个物料条目）。
 * 口径：openDemand = max(0, demand − issued)，net = max(0, openDemand − onHand)。
 */
@Data
public class RequirementLine {

    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    /** 需求池里所有工单按 BOM 展开后的累计需求（只含采购件） */
    private BigDecimal demandQty;

    /** 已发料净额（ISSUED 领料单的 issue − returned） */
    private BigDecimal issuedQty;

    /** ERP 领料仓结存，null = 库存未知 */
    private BigDecimal onHandQty;

    /** 还没出库的需求 = max(0, demand − issued) */
    private BigDecimal openDemandQty;

    /** 净需求（要买的量），库存未知时为 null */
    private BigDecimal netQty;

    /** ERP 采购价，null = 主数据没价 */
    private BigDecimal purchasePrice;

    /** 建议采购金额 = net × purchasePrice，任一为 null 时为 null */
    private BigDecimal amount;

    /** 有多少张工单需要这个物料 */
    private Integer orderCount;

    /** 结存未知：此时 netQty 为 null，也不算缺料 */
    private Boolean unknown;
}
