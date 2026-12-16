package com.yichen.mes.base.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 多级 BOM 展开的一行（对应 SAP CS12 展开结果的一行） */
@Data
public class BomExplodeLine {

    /** 层级：顶层组件的 level = 1 */
    private Integer level;

    /** 物料路径，如 `MES-E2E-001 > SUB-001 > BOLT-M8` */
    private String path;

    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    /** 本层单位用量（上层 BOM 行上的 qtyPer） */
    private BigDecimal qtyPer;

    /** 本层损耗率 */
    private BigDecimal lossRate;

    /** 逐层累计需求（已含各层损耗） */
    private BigDecimal demandQty;

    /** MAKE = 自制（有 ACTIVE BOM，需子工单）；BUY = 采购/外协 */
    private String makeOrBuy;

    /** 自制件的 ACTIVE BOM id */
    private Long bomId;

    /** 自制件的路线 id（BOM 绑定优先，否则取产品 ACTIVE 路线） */
    private Long routingId;

    /** 在上层 BOM 行上登记的投入工序序号（空 = 末工序） */
    private Integer operationSeq;
}
