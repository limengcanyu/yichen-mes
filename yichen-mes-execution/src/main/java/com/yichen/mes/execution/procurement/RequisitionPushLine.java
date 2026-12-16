package com.yichen.mes.execution.procurement;

import lombok.Data;

import java.math.BigDecimal;

/** 推送行：一行一个物料，数量是净需求（不是毛需求） */
@Data
public class RequisitionPushLine {

    private Long materialId;

    private BigDecimal quantity;

    /** 建议单价（ERP 物料采购价），可空 —— 空则由 ERP 转单时回退主数据价 */
    private BigDecimal price;

    private String remark;
}
