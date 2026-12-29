package com.yichen.mes.execution.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.mes.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * M120 委外收货台账：一行 = 一次「外协厂送回成品、ERP 委外收货入库」。
 *
 * <p>与 M119 的下发台账同一定位：ERP 是入库与成本的权威，本表只留痕。
 * 三个金额全部来自 ERP 回执，MES 不做第二份成本计算（设计文档 D3）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("wo_subcontract_receipt")
public class SubcontractReceipt extends BaseEntity {

    /** 台账单号（SRD + 年月 + 序号），仅本页展示；ERP 单号见 {@link #erpReceiptNo} */
    private String docNo;

    /** 委外下发台账 id */
    private Long dispatchId;

    private String dispatchDocNo;

    private Long workOrderId;

    private String workOrderDocNo;

    private Long operationTaskId;

    private Integer operationSeq;

    private LocalDate receiptDate;

    /** 本次收回成品数量 */
    private BigDecimal quantity;

    /** ERP 回执：本次收走的我方供料成本 */
    private BigDecimal componentCostAmount;

    /** ERP 回执：本次加工费 = 数量 × 单价 */
    private BigDecimal processingAmount;

    /** ERP 回执：成品入库成本合计 = 料钱 + 加工费 */
    private BigDecimal totalAmount;

    /** ERP 收货单号（SCR...） */
    private String erpReceiptNo;

    /** POSTED 已过账（同步调用，没有中间态） */
    private String status;

    /** 本委外单的第几次收货：幂等键 SUBCON_RCPT:{dispatchId}:{seqNo} 的一部分 */
    private Integer seqNo;

    private String idempotencyKey;

    public static final String STATUS_POSTED = "POSTED";
}
