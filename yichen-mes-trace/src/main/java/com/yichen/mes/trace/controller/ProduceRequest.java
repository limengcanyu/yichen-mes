package com.yichen.mes.trace.controller;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** 产出成品批次请求 */
@Data
public class ProduceRequest {
    private String materialCode;
    private BigDecimal qty;
    private Long workOrderId;
    private List<Long> inputBatchIds;
}
