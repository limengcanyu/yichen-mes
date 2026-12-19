package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 落单生成的一张工单：M24-E 起同一物料可按交期生成多张，靠 {@code dueDate} 区分 */
@Data
public class MrpMakeOrder {

    private Long materialId;

    private String materialCode;

    private String materialName;

    private Long workOrderId;

    private String workOrderNo;

    private BigDecimal quantity;

    /** 需求日（= 生成工单的交期）：同一物料两张工单只有单号不同会让人以为是重复落单 */
    private LocalDate dueDate;
}
