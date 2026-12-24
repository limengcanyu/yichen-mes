package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 领料建议行（不落库，只供页面填表） */
@Data
public class MaterialSuggestLine {

    private Integer lineNo;

    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal qtyPer;

    private BigDecimal lossRate;

    private Boolean isKey;

    /** 建议领料量 = qtyPer × planQty ÷ baseQty × (1 + lossRate) */
    private BigDecimal suggestQty;

    /** ERP 领料仓结存；ERP 不可用时为 null */
    private BigDecimal onHandQty;

    /** 缺口 = suggestQty - onHandQty，仅当 onHandQty 有值时才计算 */
    private BigDecimal shortage;

    /**
     * 追踪方式（M67）：NONE / LOT / SERIAL。SERIAL 行必须逐件选号，前端据此把行切成「选号」而不是「选批次」。
     */
    private String tracking;

    /** 一期恒为 1（预留多级展开） */
    private Integer level;
}
