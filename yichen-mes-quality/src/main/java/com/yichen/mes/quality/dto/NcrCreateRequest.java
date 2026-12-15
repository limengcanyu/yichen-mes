package com.yichen.mes.quality.dto;

import lombok.Data;

import java.math.BigDecimal;

/** NCR 创建请求 */
@Data
public class NcrCreateRequest {
    private Long inspectionOrderId;
    private String sourceType;
    private String defectCode;
    private String description;
    private BigDecimal qty;
}
