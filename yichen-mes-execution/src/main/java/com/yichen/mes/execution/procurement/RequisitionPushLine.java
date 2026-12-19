package com.yichen.mes.execution.procurement;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 推送行：一行一个物料，数量是净需求（不是毛需求） */
@Data
public class RequisitionPushLine {

    private Long materialId;

    private BigDecimal quantity;

    /** 需求到货日（M24-F）：PR 行交期，ERP 侧 MRP 回读在途时据此分档；空 = 未指定 */
    private LocalDate deliveryDate;

    /** 建议单价（ERP 物料采购价），可空 —— 空则由 ERP 转单时回退主数据价 */
    private BigDecimal price;

    private String remark;
}
