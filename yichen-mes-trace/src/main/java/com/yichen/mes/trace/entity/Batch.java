package com.yichen.mes.trace.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 批次台账：来料/生产/成品批次。状态见 States.BATCH */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("tr_batch")
public class Batch extends BaseEntity {

    /** 批次号：<物料编码>-<yyyyMMdd>-<序号> */
    private String batchNo;

    /** 物料 ID（ERP base_material.id） */
    private Long materialId;

    /** 物料编码（冗余，用于批次号与追溯展示） */
    private String materialCode;

    /** INCOMING(来料) / PRODUCTION(在制品) / PRODUCT(成品) */
    private String batchType;

    private BigDecimal qty;

    /** 剩余数量，不变量：0 ≤ remainingQty ≤ qty */
    private BigDecimal remainingQty;

    /** 供应商 ID（来料批次） */
    private Long supplierId;

    /** 来源单号（采购单/生产订单） */
    private String sourceOrderNo;

    /** 来源工单（成品批次） */
    private Long workOrderId;

    private LocalDate expireDate;

    /** AVAILABLE / LOCKED / CONSUMED / EXPIRED */
    private String status;
}
