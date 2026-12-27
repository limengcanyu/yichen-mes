package com.yichen.mes.trace.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 批次台账：来料/生产/成品批次。状态见 States.BATCH */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("tr_batch")
public class Batch extends BaseEntity {

    /** 批次来源（M112）：本地手工建档 */
    public static final String SOURCE_MANUAL = "MANUAL";

    /** 批次来源（M112）：从 ERP 库存桶镜像（由 {@code ErpBatchMirrorService} 建立） */
    public static final String SOURCE_ERP = "ERP";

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

    /**
     * 批次来源（M112）：MANUAL 手工建档 / ERP 从 ERP 库存桶镜像。
     *
     * <p>{@code ERP} 行由 {@code ErpBatchMirrorService} 按需建立，{@code remainingQty} 是
     * 「上次同步那一刻」的快照，<b>不参与领料充足性拦截</b>——真实可用量在 ERP，
     * 拦截由 ERP 出库校验完成（不够则 30001，再由 M111 降级兜底）。
     */
    private String source;

    /** ERP 仓库 ID，仅 ERP 镜像批次有值（留痕用，不进唯一键） */
    private Long warehouseId;

    /** 上次从 ERP 同步可用量的时刻；手工批次为空 */
    private LocalDateTime erpSyncedTime;
}
