package com.yichen.mes.quality.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 检验项记录请求 */
@Data
public class ItemRequest {
    private String itemName;
    private String spec;
    private String measuredValue;
    private BigDecimal upper;
    private BigDecimal lower;
    private String unit;
    private String method;
    /** OK / NG / SKIP */
    private String judgement;
}
