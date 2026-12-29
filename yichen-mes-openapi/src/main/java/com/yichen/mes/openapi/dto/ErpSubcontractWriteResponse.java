package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 委外加工单创建响应（ERP M118 契约）。 */
@Data
public class ErpSubcontractWriteResponse {

    private String bizNo;

    private String externalNo;

    private String sourceRef;

    private String status;

    private Integer lineCount;

    private BigDecimal totalProcessingAmount;

    /** ERP 判为「同键同体重放」时为 true */
    private Boolean idempotent;
}
