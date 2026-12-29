package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** M120 委外收货台账视图（工单抽屉委外区展示；金额全部来自 ERP 回执） */
@Data
public class SubcontractReceiptView {

    private Long id;

    private String docNo;

    private Long dispatchId;

    private String dispatchDocNo;

    private Long workOrderId;

    private String workOrderDocNo;

    private Long operationTaskId;

    private Integer operationSeq;

    private LocalDate receiptDate;

    private BigDecimal quantity;

    private BigDecimal componentCostAmount;

    private BigDecimal processingAmount;

    private BigDecimal totalAmount;

    private String erpReceiptNo;

    private String status;

    private Integer seqNo;
}
