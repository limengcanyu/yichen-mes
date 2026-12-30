package com.yichen.mes.trace.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.math.BigDecimal;

/** 停用批次结果（M123）：清零了多少、从哪个状态变成 VOID */
@Data
@AllArgsConstructor
public class BatchVoidResult {

    private Long id;

    private String batchNo;

    private String materialCode;

    /** 停用时清掉的账面余量（这些量在 ERP 从未存在过） */
    private BigDecimal clearedQty;

    private String status;

    private String reason;
}
