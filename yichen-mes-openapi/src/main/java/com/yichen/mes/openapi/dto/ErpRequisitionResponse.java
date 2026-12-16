package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** ERP 开放平台请购单响应（ERP RequisitionWriteResponse 的同构镜像） */
@Data
public class ErpRequisitionResponse {

    /** ERP 请购单号 PR... */
    private String bizNo;

    private String externalNo;

    private String status;

    private Integer lineCount;

    private BigDecimal totalAmount;

    private Boolean idempotent;
}
