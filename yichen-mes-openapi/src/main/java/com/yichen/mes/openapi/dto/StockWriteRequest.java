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

    /** 批次号（M16，可空）：必须与 ERP 侧 StockWriteRequest 同名字段一致，否则 Jackson 静默丢弃 */
    private String batchNo;

    private BigDecimal quantity;

    private BigDecimal price;

    /** 外部业务单号（工单号），写入 ERP 库存流水 biz_no */
    private String externalNo;

    /** 本次入库冲销的原出库业务单号（ERP 按它的出库单价入账）；出库接口忽略 */
    private String sourceBizNo;

    /** 质量结论（入库用）：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
    private String qualityStatus;

    /** 来源检验单号（入库用） */
    private String inspectionNo;

    private String remark;
}
