package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** BOM 子件的到位情况（单层展开） */
@Data
public class CtpMaterial {

    private Long componentMaterialId;

    private String componentCode;

    private String componentName;

    /** 需求量 = qtyPer × (1 + lossRate) × 承诺数量 */
    private BigDecimal requiredQty;

    private LocalDate readyDate;

    /** ON_HAND / IN_TRANSIT / WORK_ORDER / NONE */
    private String source;

    /** 提前期未维护 / 无任何供给：日期不可信，需人工确认 */
    private boolean unreliable;
}
