package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 一行待承诺：物料 + 数量 + 期望交期 */
@Data
public class AtpCheckLine {

    /** ERP 物料 id（与 md_material.erp_material_id 对齐） */
    private Long materialId;

    private BigDecimal qty;

    /** 期望交期（客户要求的日子） */
    private LocalDate requestDate;
}
