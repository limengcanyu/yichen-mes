package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 落单生成的一张工单（一物料一单） */
@Data
public class MrpMakeOrder {

    private Long materialId;

    private String materialCode;

    private String materialName;

    private Long workOrderId;

    private String workOrderNo;

    private BigDecimal quantity;
}
