package com.yichen.mes.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * ERP 批次级可用库存（M112，对应 ERP {@code GET /open/v1/inventory/batches} 的返回）。
 *
 * <p>只读投影：ERP 是库存真值，MES 不在这里做任何数量判断，只把字段搬到
 * {@code ErpBatchSnapshot} 交给追溯域去镜像。
 *
 * <p>ERP 侧<b>不会返回 {@code DEFAULT} 桶</b>（那是「该物料不按批次管理」的公共桶），
 * 所以这里的 {@code batchNo} 一定是真实批号。
 */
@Data
public class ErpBatchDto {

    private Long materialId;

    private String materialCode;

    private Long warehouseId;

    private String batchNo;

    /** 可用量，与 ERP 库存台账同口径（不扣锁定量） */
    private BigDecimal quantity;

    private BigDecimal lockedQty;

    private BigDecimal costPrice;

    // ---- 批次档案属性，ERP 未建档时为 null ----

    private LocalDate expiryDate;

    private String supplierBatchNo;

    /** ACTIVE / FROZEN / EXPIRED */
    private String batchStatus;

    /** PURCHASE / PRODUCTION / ADJUST / MANUAL */
    private String sourceType;

    private String sourceDocNo;
}
