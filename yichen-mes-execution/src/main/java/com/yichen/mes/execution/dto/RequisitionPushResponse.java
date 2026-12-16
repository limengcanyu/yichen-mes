package com.yichen.mes.execution.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 生成请购单结果 */
@Data
public class RequisitionPushResponse {

    /** MES 批次号 RP... */
    private String docNo;

    /** ERP 请购单号 PR... */
    private String erpBizNo;

    /** ERP 单据状态（SUBMITTED 等） */
    private String status;

    private Integer lineCount;

    private BigDecimal totalAmount;

    /** true = 命中 ERP 幂等缓存 / 复用已成功批次，本次未新建单据 */
    private Boolean idempotent;

    private String payloadJson;
}
