package com.yichen.mes.execution.dto;

import lombok.Data;

/** 撤销本地单据（M122）：reason 必填，落到 outbox remark 与领料单 remark */
@Data
public class OutboxRevokeRequest {

    private String reason;
}
