package com.yichen.mes.trace.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 批次创建请求 */
@Data
public class BatchCreateRequest {

    private String materialCode;
    private Long materialId;
    private String batchType;
    private BigDecimal qty;
    private Long supplierId;
    private String sourceOrderNo;
    private Long workOrderId;
    private LocalDate expireDate;
}
