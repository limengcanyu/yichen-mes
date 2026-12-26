package com.yichen.mes.openapi.reconcile;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 对账用的「MES 单据」投影（M106）：一张已过账的领料 / 退料 / 完工单。
 *
 * <p>只挑对账需要的列：单据号、类型、业务日期、工单号、数量合计、金额合计、单据状态。
 * {@code docStatus} 参与口径判断——领料单 {@code REVERSED} 时期望净量为 0（见设计 §4.3）。
 */
@Data
public class ReconcileDocRow {

    public static final String TYPE_ISSUE = "ISSUE";
    public static final String TYPE_RETURN = "RETURN";
    public static final String TYPE_COMPLETE = "COMPLETE";

    private String docNo;

    /** ISSUE / RETURN / COMPLETE */
    private String docType;

    private LocalDate docDate;

    private String workOrderDocNo;

    /** 单据数量合计（领料=发料量、退料=退料量、完工=累计完工量） */
    private BigDecimal mesQty;

    /** 单据金额合计（领料=已回写的 issued_cost_amount；退料与完工不取，恒 0） */
    private BigDecimal mesAmount;

    /** ISSUED / REVERSED / RETURNED / COMPLETED */
    private String docStatus;
}
