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

    /** 已转采购订单数量合计（M12-F 部分转单） */
    private BigDecimal convertedQty;

    /** 还未下采购的数量（请购 - 已转） */
    private BigDecimal remainingQty;

    private BigDecimal receivedQty;

    private Boolean closed;

    // ---------- 审批链（M31，ERP 现查回执） ----------

    /** NONE / RUNNING / APPROVED / REJECTED / CANCELLED；NONE 不等于通过 */
    private String approvalStatus;

    private String ruleName;

    private Integer currentStep;

    private Integer totalSteps;

    /** 驳回意见原文（仅 approvalStatus = REJECTED 时有值） */
    private String rejectReason;
}
