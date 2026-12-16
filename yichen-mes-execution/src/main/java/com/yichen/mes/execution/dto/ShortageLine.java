package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 齐套检查行：需求 vs ERP 领料仓结存 */
@Data
public class ShortageLine {

    private Long materialId;

    private String materialCode;

    private String materialName;

    private String unit;

    private BigDecimal requiredQty;

    /** ERP 结存；不可用时为 null（未知，不判缺料） */
    private BigDecimal onHandQty;

    /** 缺口 = requiredQty - onHandQty，仅结存已知时才有值 */
    private BigDecimal shortage;

    private Boolean isKey;
}
