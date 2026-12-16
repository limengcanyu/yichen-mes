package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** BOM 展开生成/复用的子工单摘要 */
@Data
public class SubOrderItem {

    private Long orderId;

    private String docNo;

    private Long materialId;

    private String materialCode;

    /** 子工单层（1 = 直接挂在根工单下） */
    private Integer bomLevel;

    private BigDecimal planQty;

    private Long bomId;

    private Long routingId;

    /** created = 新建；reused = 已存在且未改动；updated = replan 更新了数量 */
    private String action;
}
