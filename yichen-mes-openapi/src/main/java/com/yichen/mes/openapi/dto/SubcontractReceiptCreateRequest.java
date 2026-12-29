package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** M120 页面收货入参：一条下发台账收一次，数量默认剩余待收（页面自己填） */
@Data
public class SubcontractReceiptCreateRequest {

    /** 委外下发台账 id（wo_subcontract_dispatch.id） */
    private Long dispatchId;

    private BigDecimal quantity;

    /** 空则取今天 */
    private LocalDate receiptDate;

    private String batchNo;

    private String serialNos;
}
