package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** ERP 采购申请执行进度响应（与 ERP RequisitionProgressView 字段一一对应） */
@Data
public class ErpRequisitionProgress {

    private String docNo;

    private String status;

    private String orderNo;

    private String orderStatus;

    private BigDecimal requestedQty;

    private BigDecimal receivedQty;

    private Boolean closed;
}
