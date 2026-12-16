package com.yichen.mes.execution.procurement;

import lombok.Data;

import java.math.BigDecimal;

/** 推送结果：ERP 侧请购单号与状态 */
@Data
public class RequisitionPushResult {

    /** ERP 请购单号 PR... */
    private String bizNo;

    private String externalNo;

    private String status;

    private Integer lineCount;

    private BigDecimal totalAmount;

    /** true = 命中 ERP 幂等缓存，本次没有新建单据 */
    private Boolean idempotent;
}
