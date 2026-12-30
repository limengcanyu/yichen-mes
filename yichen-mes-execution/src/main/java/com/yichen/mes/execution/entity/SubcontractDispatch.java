package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * M119 委外工序下发台账：一行 = 把工单某道委外工序下发成一张 ERP 委外单。
 *
 * <p>ERP 是委外单的权威（单据、组件需求量、发料/收货都在那边），本表只留痕：
 * ERP 单号、本页幂等键、失败原因。同一道工序任务只允许一条在途台账（库级部分唯一索引）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_subcontract_dispatch")
public class SubcontractDispatch extends BaseEntity {

    /** 台账单号（SCD + 年月 + 序号），仅本页展示，与 ERP 单号不同 */
    private String docNo;

    private Long workOrderId;

    private String workOrderDocNo;

    /** 工单工序任务 id（wo_operation_task.id） */
    private Long operationTaskId;

    private Integer operationSeq;

    private String operationCode;

    private String operationName;

    private Long supplierId;

    private String supplierName;

    /** 委外数量（= 工序任务计划量） */
    private Long qty;

    /** 加工费单价（元/件） */
    private BigDecimal unitPrice;

    /** 加工费金额 = 数量 × 单价 */
    private BigDecimal processingAmount;

    /** ERP 委外单号（SC...） */
    private String erpBizNo;

    /** 传给 ERP 的 externalNo（= 台账单号），ERP 按 (external_no, source_ref) 去重 */
    private String externalNo;

    /** NEW 待下发 / SENT 已下发 / FAILED 下发失败（可重试） */
    private String status;

    private String errorMsg;

    private String idempotencyKey;

    /**
     * M121：累计退给供应商的组件数量。真值在 ERP（委外退货单 + 组件 returned_qty），
     * 这里只是回执镜像——页面「可退量」优先用 ERP 回读值，读不到才回落到本地算式。
     */
    private BigDecimal returnedQty;

    public static final String STATUS_NEW = "NEW";
    public static final String STATUS_SENT = "SENT";
    public static final String STATUS_FAILED = "FAILED";
}
