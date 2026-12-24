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

    /**
     * M67：该物料按序列号管理（ERP {@code tracking=SERIAL}）。
     * <p>为 true 时 {@code onHandQty/shortage} 一律为空、不参与「是否齐套」判断——
     * MES 没有序列号库存（设计 D2），拿件数冒充「有几个可用」就是假精确，页面只提示「可用量见 ERP」。
     */
    private Boolean serialManaged;

    /** 行级提示（M67）：如「按序列号管理，可用量见 ERP」；无提示为空 */
    private String hint;
}
