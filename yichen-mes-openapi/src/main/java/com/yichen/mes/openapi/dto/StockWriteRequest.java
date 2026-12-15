package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * ERP 开放平台库存写请求（与 yichen-erp StockWriteRequest 字段一一对应）。
 */
@Data
public class StockWriteRequest {

    /** 业务幂等键，符合 ERP 约束 ^[A-Za-z0-9_.:-]{4,128}$ */
    private String idempotencyKey;

    private Long materialId;

    private Long warehouseId;

    private BigDecimal quantity;

    private BigDecimal price;

    /** 外部业务单号（工单号），写入 ERP 库存流水 biz_no */
    private String externalNo;

    private String remark;
}
