package com.yichen.mes.execution.dto;

import lombok.Data;

/** 撤销本地单据回执（M122） */
@Data
public class OutboxRevokeResult {

    private Long outboxId;

    private String issueDocNo;

    private Long issueId;

    /** 撤销后的事件状态，固定 IGNORED */
    private String status;

    /** 撤销后是否通知了 ERP（本场景恒为 false，留着便于前端统一处理） */
    private boolean erpNotified;

    private String reason;
}
